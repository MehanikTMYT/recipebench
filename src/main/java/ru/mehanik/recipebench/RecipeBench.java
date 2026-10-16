package ru.mehanik.recipebench;

import com.google.gson.GsonBuilder;
import com.sun.management.ThreadMXBean;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Server-side benchmark of recipe-heavy work, run when -Drecipebench.mode=<label> is set.
 * Phases: lookup (crafting + smelting), shift-craft (incl. a component-carrying recipe), furnaces (MSPT, outputs),
 * reload (time) and a datapack override of a smelting recipe (furnace cache invalidation).
 */
@Mod("recipebench")
public final class RecipeBench {
    static final Logger LOG = LogManager.getLogger("recipebench");
    static final String MODE = System.getProperty("recipebench.mode");
    static final Map<String, Object> REPORT = new LinkedHashMap<>();
    static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    record Step(int afterTicks, java.util.function.Consumer<MinecraftServer> action) {}
    static final Deque<Step> STEPS = new ArrayDeque<>();
    static int wait;
    static long tickStart;
    static List<Long> tickNanos;

    public RecipeBench(IEventBus bus) {
        if (MODE == null) return;
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> start(e.getServer()));
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Pre.class, e -> tickStart = System.nanoTime());
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> {
            if (tickNanos != null) tickNanos.add(System.nanoTime() - tickStart);
            if (wait > 0) { wait--; return; }
            Step s = STEPS.poll();
            if (s == null) return;
            try { s.action().accept(e.getServer()); } catch (Throwable t) { LOG.error("step failed", t); REPORT.put("error_" + STEPS.size(), t.toString()); }
            Step next = STEPS.peek();
            if (next != null) wait = next.afterTicks();
        });
    }

    static long alloc() { return THREADS.getThreadAllocatedBytes(Thread.currentThread().threadId()); }

    static Map<String, Object> stats(long[] ns) {
        long[] s = ns.clone(); Arrays.sort(s);
        double mean = Arrays.stream(s).average().orElse(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", s.length); m.put("mean_ns", Math.round(mean));
        m.put("p50_ns", s[s.length / 2]); m.put("p95_ns", s[(int) (s.length * 0.95)]); m.put("p99_ns", s[(int) (s.length * 0.99)]);
        return m;
    }

    static void start(MinecraftServer server) {
        REPORT.put("mode", MODE);
        REPORT.put("mods", ModList.get().getMods().stream().map(m -> m.getModId()).filter(id -> id.matches("fast.*|placebo|polymorph.*|modernfix|servercore|lithium|staaaaaaaaaaaack|async|ferritecore|clumps|alternate_current")).sorted().toList());
        ServerLevel level = server.overworld();
        for (int x = -2; x <= 3; x++) for (int z = -2; z <= 3; z++) level.setChunkForced(x, z, true);
        heap("heap_start_mb");
        STEPS.add(new Step(40, s -> lookups(level)));
        STEPS.add(new Step(5, s -> setupCrafting(level)));
        // shift craft: fill grid, wait 8 ticks (FastWorkbench recomputes the result on a 5-tick window), click; x200
        for (int i = 0; i < 200; i++) {
            STEPS.add(new Step(2, s -> fillPlanks()));
            STEPS.add(new Step(8, s -> clickPlanks()));
        }
        STEPS.add(new Step(2, s -> fillShulker()));
        STEPS.add(new Step(8, s -> clickShulker()));
        STEPS.add(new Step(5, s -> placeFurnaces(level)));
        STEPS.add(new Step(5, s -> { tickNanos = new ArrayList<>(); allocMark = alloc(); }));
        STEPS.add(new Step(1200, s -> furnaceReport(level, "furnaces")));
        STEPS.add(new Step(5, RecipeBench::reloadTimed));
        STEPS.add(new Step(200, s -> overrideRecipe(s)));
        STEPS.add(new Step(400, s -> furnaceReport(level, "after_override")));
        // entities (added 2026-10-16 for Lithium/ServerCore/Stxck): AI + collisions + cramming, then a mass item drop
        STEPS.add(new Step(5, s -> spawnMobs(level)));
        STEPS.add(new Step(400, s -> entityReport(level, "entities_mobs")));
        STEPS.add(new Step(5, s -> { itemsSpawned = 0; tickNanos = new ArrayList<>(); allocMark = alloc(); }));
        for (int b = 0; b < 10; b++) { final int batch = b; STEPS.add(new Step(1, s -> spawnItems(level, batch))); }
        STEPS.add(new Step(400, s -> entityReport(level, "entities_items")));
        STEPS.add(new Step(5, s -> finish(s)));
        wait = 40;
    }

    // ---------- lookups ----------
    static List<CraftingInput> craftingInputs(RecipeMap map) {
        List<CraftingInput> inputs = new ArrayList<>();
        for (RecipeHolder<CraftingRecipe> h : map.byType(RecipeType.CRAFTING)) {
            if (inputs.size() >= 3000) break;
            Recipe<?> r = h.value();
            if (r instanceof ShapedRecipe shaped) {
                List<ItemStack> items = new ArrayList<>();
                for (Optional<Ingredient> o : shaped.getIngredients()) items.add(o.map(RecipeBench::first).orElse(ItemStack.EMPTY));
                if (items.stream().anyMatch(i -> !i.isEmpty())) inputs.add(CraftingInput.of(shaped.getWidth(), shaped.getHeight(), items));
            } else if (!r.isSpecial()) {
                List<ItemStack> items = new ArrayList<>();
                for (Ingredient ing : r.placementInfo().ingredients()) items.add(first(ing));
                if (!items.isEmpty() && items.size() <= 9) {
                    while (items.size() < 9) items.add(ItemStack.EMPTY);
                    inputs.add(CraftingInput.of(3, 3, items));
                }
            }
        }
        RandomSource rng = RandomSource.create(0x5EED);
        for (int n = 0; n < 2000; n++) {
            List<ItemStack> items = new ArrayList<>();
            for (int i = 0; i < 9; i++) {
                Item it = rng.nextBoolean() ? BuiltInRegistries.ITEM.byId(rng.nextInt(BuiltInRegistries.ITEM.size())) : Items.AIR;
                items.add(it == null || it == Items.AIR ? ItemStack.EMPTY : new ItemStack(it));
            }
            inputs.add(CraftingInput.of(3, 3, items));
        }
        return inputs;
    }

    static ItemStack first(Ingredient ing) {
        return ing.items().findFirst().map(h -> new ItemStack(h.value())).orElse(ItemStack.EMPTY);
    }

    static void lookups(ServerLevel level) {
        RecipeManager rm = level.getServer().getRecipeManager();
        RecipeMap map = rm.recipeMap();
        REPORT.put("recipes_total", map.values().size());
        REPORT.put("recipes_crafting", map.byType(RecipeType.CRAFTING).size());
        List<CraftingInput> inputs = craftingInputs(map);
        // warm-up (also builds FastSuite's lazy index; its cost is measured separately)
        long t0 = System.nanoTime();
        rm.getRecipeFor(RecipeType.CRAFTING, inputs.get(0), level);
        REPORT.put("first_lookup_ns", System.nanoTime() - t0);
        for (CraftingInput in : inputs) rm.getRecipeFor(RecipeType.CRAFTING, in, level);
        long[] ns = new long[inputs.size() * 5];
        long hash = 0; int matched = 0; int k = 0;
        long a0 = alloc();
        for (int round = 0; round < 5; round++) {
            for (CraftingInput in : inputs) {
                long s = System.nanoTime();
                Optional<RecipeHolder<CraftingRecipe>> r = rm.getRecipeFor(RecipeType.CRAFTING, in, level);
                ns[k++] = System.nanoTime() - s;
                if (round == 0) { if (r.isPresent()) { matched++; hash = hash * 31 + r.get().id().identifier().hashCode(); } else hash = hash * 31 + 7; }
            }
        }
        Map<String, Object> c = stats(ns);
        c.put("inputs", inputs.size()); c.put("matched", matched); c.put("result_hash", Long.toHexString(hash));
        c.put("alloc_bytes_per_lookup", (alloc() - a0) / ns.length);
        REPORT.put("lookup_crafting", c);

        List<SingleRecipeInput> smelt = new ArrayList<>();
        for (RecipeHolder<SmeltingRecipe> h : map.byType(RecipeType.SMELTING)) smelt.add(new SingleRecipeInput(first(h.value().input())));
        for (int i = 0; i < 1000; i++) smelt.add(new SingleRecipeInput(new ItemStack(BuiltInRegistries.ITEM.byId(i % BuiltInRegistries.ITEM.size()))));
        long[] ns2 = new long[smelt.size() * 5]; k = 0; hash = 0;
        a0 = alloc();
        for (int round = 0; round < 5; round++) for (SingleRecipeInput in : smelt) {
            long s = System.nanoTime();
            var r = rm.getRecipeFor(RecipeType.SMELTING, in, level);
            ns2[k++] = System.nanoTime() - s;
            if (round == 0) hash = hash * 31 + r.map(x -> x.id().identifier().hashCode()).orElse(7);
        }
        Map<String, Object> sm = stats(ns2); sm.put("inputs", smelt.size()); sm.put("result_hash", Long.toHexString(hash));
        sm.put("alloc_bytes_per_lookup", (alloc() - a0) / ns2.length);
        REPORT.put("lookup_smelting", sm);
    }

    // ---------- shift craft ----------
    static BlockPos tablePos = new BlockPos(0, 200, 0);
    static net.minecraft.world.inventory.CraftingMenu menu;
    static net.minecraft.world.entity.player.Player player;

    static void setupCrafting(ServerLevel level) {
        level.setBlockAndUpdate(tablePos, Blocks.CRAFTING_TABLE.defaultBlockState());
        player = FakePlayerFactory.getMinecraft(level);
        player.setPos(0.5, 201, 0.5);
        menu = new net.minecraft.world.inventory.CraftingMenu(1, player.getInventory(),
            net.minecraft.world.inventory.ContainerLevelAccess.create(level, tablePos));
    }

    static int countInventory(net.minecraft.world.item.Item item) {
        int n = 0;
        for (ItemStack s : player.getInventory().getNonEquipmentItems()) if (s.is(item)) n += s.getCount();
        return n;
    }

    static final List<Long> craftNs = new ArrayList<>();
    static int planksTotal; static boolean conserved = true; static long craftAlloc;

    static void fillPlanks() {
        player.getInventory().clearContent();
        menu.getSlot(1).set(new ItemStack(Items.OAK_LOG, 64));
    }

    static void clickPlanks() {
        long a0 = alloc();
        long s = System.nanoTime();
        menu.clicked(0, 0, net.minecraft.world.inventory.ContainerInput.QUICK_MOVE, player);
        craftNs.add(System.nanoTime() - s);
        craftAlloc += alloc() - a0;
        int planks = countInventory(Items.OAK_PLANKS);
        int logsLeft = menu.getSlot(1).getItem().getCount();
        planksTotal += planks;
        if (planks + logsLeft * 4 != 256) conserved = false;
        menu.getSlot(1).set(ItemStack.EMPTY);
        Map<String, Object> p = stats(craftNs.stream().mapToLong(Long::longValue).toArray());
        p.put("planks_total", planksTotal); p.put("conserved", conserved);
        p.put("alloc_bytes_per_craft", craftAlloc / craftNs.size());
        shiftReport().put("oak_planks_x200", p);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> shiftReport() {
        return (Map<String, Object>) REPORT.computeIfAbsent("shift_craft", k -> new LinkedHashMap<String, Object>());
    }

    static void fillShulker() {
        player.getInventory().clearContent();
        ItemStack box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.DIAMOND, 7))));
        menu.getSlot(1).set(box);
        menu.getSlot(2).set(new ItemStack(Items.RED_DYE));
    }

    static void clickShulker() {
        menu.clicked(0, 0, net.minecraft.world.inventory.ContainerInput.QUICK_MOVE, player);
        ItemStack red = player.getInventory().getNonEquipmentItems().stream().filter(st -> st.is(Items.RED_SHULKER_BOX)).findFirst().orElse(ItemStack.EMPTY);
        ItemContainerContents cc = red.get(DataComponents.CONTAINER);
        shiftReport().put("shulker_dye_keeps_contents", cc != null && cc.nonEmptyItemCopyStream().anyMatch(st -> st.is(Items.DIAMOND) && st.getCount() == 7));
        shiftReport().put("shulker_dye_input_consumed", menu.getSlot(1).getItem().isEmpty() && menu.getSlot(2).getItem().isEmpty());
        menu.getSlot(1).set(ItemStack.EMPTY); menu.getSlot(2).set(ItemStack.EMPTY);
    }

    /** FastWorkbench defers grid updates; give the result slot a chance to be computed as a player would see it. */
    static void settle() {
        if (menu.getSlot(0).getItem().isEmpty()) {
            // vanilla computes on slotsChanged; FastWorkbench queues — trigger its immediate path via a second change
            menu.slotsChanged(menu.getSlot(1).container);
        }
    }

    // ---------- furnaces ----------
    static final List<BlockPos> FURNACES = new ArrayList<>();
    static long allocMark;

    static void placeFurnaces(ServerLevel level) {
        for (int x = 0; x < 32; x++) for (int z = 0; z < 32; z++) {
            BlockPos pos = new BlockPos(-20 + x * 2, 150, -20 + z * 2);
            level.setBlockAndUpdate(pos, Blocks.FURNACE.defaultBlockState());
            if (level.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity f) {
                f.setItem(0, new ItemStack(Items.RAW_IRON, 64));
                f.setItem(1, new ItemStack(Items.COAL, 64));
                FURNACES.add(pos);
            }
        }
        REPORT.put("furnaces_placed", FURNACES.size());
    }

    static void furnaceReport(ServerLevel level, String key) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (tickNanos != null && !tickNanos.isEmpty()) {
            long[] t = tickNanos.stream().mapToLong(Long::longValue).toArray();
            Map<String, Object> s = stats(t);
            m.put("mspt_mean", (Long) s.get("mean_ns") / 1e6); m.put("mspt_p50", (Long) s.get("p50_ns") / 1e6);
            m.put("mspt_p95", (Long) s.get("p95_ns") / 1e6); m.put("mspt_p99", (Long) s.get("p99_ns") / 1e6); m.put("ticks", t.length);
            m.put("server_thread_alloc_mb", (alloc() - allocMark) / 1048576.0);
        }
        Map<String, Integer> outputs = new TreeMap<>();
        for (BlockPos pos : FURNACES) if (level.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity f) {
            ItemStack o = f.getItem(2);
            if (!o.isEmpty()) outputs.merge(BuiltInRegistries.ITEM.getKey(o.getItem()).toString(), o.getCount(), Integer::sum);
        }
        m.put("outputs", outputs);
        REPORT.put(key, m);
        tickNanos = new ArrayList<>(); allocMark = alloc();
    }

    // ---------- entities ----------
    static final BlockPos PEN = new BlockPos(100, 120, 100);
    static final int PEN_SIZE = 48;
    static long itemsSpawned;

    static void spawnMobs(ServerLevel level) {
        for (int x = -1; x <= 4; x++) for (int z = -1; z <= 4; z++) level.setChunkForced((PEN.getX() >> 4) + x, (PEN.getZ() >> 4) + z, true);
        for (int x = -1; x <= PEN_SIZE; x++) for (int z = -1; z <= PEN_SIZE; z++) {
            level.setBlockAndUpdate(PEN.offset(x, -1, z), Blocks.STONE.defaultBlockState());
            boolean wall = x < 0 || z < 0 || x == PEN_SIZE || z == PEN_SIZE;
            for (int y = 0; y < 3; y++) level.setBlockAndUpdate(PEN.offset(x, y, z), wall ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState());
            if (!wall) level.setBlockAndUpdate(PEN.offset(x, 3, z), Blocks.GLASS.defaultBlockState());
        }
        RandomSource rng = RandomSource.create(42);
        int cows = 0, villagers = 0;
        for (int i = 0; i < 260; i++) {
            var type = i < 200 ? net.minecraft.world.entity.EntityType.COW : net.minecraft.world.entity.EntityType.VILLAGER;
            var e = type.create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
            if (e == null) continue;
            e.setPos(PEN.getX() + 0.5 + rng.nextInt(PEN_SIZE), PEN.getY(), PEN.getZ() + 0.5 + rng.nextInt(PEN_SIZE));
            if (level.addFreshEntity(e)) { if (i < 200) cows++; else villagers++; }
        }
        REPORT.put("mobs_spawned", Map.of("cow", cows, "villager", villagers));
        tickNanos = new ArrayList<>(); allocMark = alloc();
    }

    /** 2000 drops in 10 batches of 200 (one per tick) over the whole pen — a mob-farm / mass-break burst. */
    static void spawnItems(ServerLevel level, int batch) {
        RandomSource rng = RandomSource.create(7 + batch);
        Item[] types = {Items.COBBLESTONE, Items.DIRT, Items.OAK_LOG, Items.IRON_INGOT, Items.GOLD_INGOT, Items.REDSTONE, Items.COAL, Items.WHEAT,
            Items.CARROT, Items.POTATO, Items.STRING, Items.BONE, Items.ROTTEN_FLESH, Items.ARROW, Items.GUNPOWDER, Items.OAK_PLANKS, Items.STICK,
            Items.SAND, Items.GRAVEL, Items.FLINT};
        for (int i = batch * 200; i < batch * 200 + 200; i++) {
            ItemStack st = new ItemStack(types[i % types.length], 1 + rng.nextInt(8));
            itemsSpawned += st.getCount();
            var ie = new net.minecraft.world.entity.item.ItemEntity(level, PEN.getX() + 1 + rng.nextInt(PEN_SIZE - 2) + rng.nextDouble(), PEN.getY() + 0.5, PEN.getZ() + 1 + rng.nextInt(PEN_SIZE - 2) + rng.nextDouble(), st);
            ie.setPickUpDelay(32767);
            level.addFreshEntity(ie);
        }
        REPORT.put("items_spawned", itemsSpawned);
    }

    static void entityReport(ServerLevel level, String key) {
        Map<String, Object> m = new LinkedHashMap<>();
        long[] t = tickNanos.stream().mapToLong(Long::longValue).toArray();
        Map<String, Object> st = stats(t);
        long[] srt = t.clone(); Arrays.sort(srt);
        m.put("mspt_mean", (Long) st.get("mean_ns") / 1e6); m.put("mspt_p95", (Long) st.get("p95_ns") / 1e6);
        m.put("mspt_p99", (Long) st.get("p99_ns") / 1e6); m.put("mspt_max", srt[srt.length - 1] / 1e6); m.put("ticks", t.length);
        m.put("server_thread_alloc_mb", (alloc() - allocMark) / 1048576.0);
        var box = new net.minecraft.world.phys.AABB(PEN.getX() - 2, PEN.getY() - 3, PEN.getZ() - 2, PEN.getX() + PEN_SIZE + 2, PEN.getY() + 6, PEN.getZ() + PEN_SIZE + 2);
        Map<String, Integer> alive = new TreeMap<>();
        for (var e : level.getEntities((net.minecraft.world.entity.Entity) null, box, e -> e instanceof net.minecraft.world.entity.LivingEntity))
            alive.merge(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(), 1, Integer::sum);
        m.put("alive", alive);
        long items = 0; int itemEntities = 0;
        for (var e : level.getEntities((net.minecraft.world.entity.Entity) null, box, e -> e instanceof net.minecraft.world.entity.item.ItemEntity)) {
            itemEntities++; items += ((net.minecraft.world.entity.item.ItemEntity) e).getItem().getCount();
        }
        m.put("item_entities", itemEntities); m.put("items_total", items);
        if (key.equals("entities_items")) m.put("items_conserved", items == itemsSpawned);
        REPORT.put(key, m);
        tickNanos = new ArrayList<>(); allocMark = alloc();
    }

    // ---------- reload / override ----------
    static void reloadTimed(MinecraftServer server) {
        long s = System.nanoTime();
        server.reloadResources(server.getPackRepository().getSelectedIds()).whenComplete((v, t) ->
            REPORT.put("reload_ms", (System.nanoTime() - s) / 1e6));
    }

    static void overrideRecipe(MinecraftServer server) {
        // clear furnace outputs so the next report only counts post-override results
        for (BlockPos pos : FURNACES) if (server.overworld().getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity f) f.setItem(2, ItemStack.EMPTY);
        try {
            Path dir = server.getWorldPath(LevelResource.DATAPACK_DIR).resolve("rb_override");
            Path recipe = dir.resolve("data/minecraft/recipe/iron_ingot_from_smelting_raw_iron.json");
            Files.createDirectories(recipe.getParent());
            Files.writeString(dir.resolve("pack.mcmeta"), "{\"pack\":{\"description\":\"rb\",\"min_format\":1,\"max_format\":10000,\"pack_format\":101}}");
            Files.writeString(recipe, "{\"type\":\"minecraft:smelting\",\"category\":\"misc\",\"ingredient\":\"minecraft:raw_iron\",\"result\":{\"id\":\"minecraft:gold_ingot\"},\"experience\":0.7,\"cookingtime\":200}");
            server.getPackRepository().reload();
            List<String> ids = new ArrayList<>(server.getPackRepository().getSelectedIds());
            ids.add("file/rb_override");
            long s = System.nanoTime();
            server.reloadResources(ids).whenComplete((v, t) -> {
                REPORT.put("override_reload_ms", (System.nanoTime() - s) / 1e6);
                REPORT.put("override_applied", t == null && server.getPackRepository().getSelectedIds().contains("file/rb_override"));
            });
        } catch (Exception e) { REPORT.put("override_error", e.toString()); }
        tickNanos = new ArrayList<>(); allocMark = alloc();
    }

    static void heap(String key) {
        System.gc();
        Runtime rt = Runtime.getRuntime();
        REPORT.put(key, (rt.totalMemory() - rt.freeMemory()) / 1048576);
    }

    static void finish(MinecraftServer server) {
        heap("heap_end_mb");
        try {
            Path out = server.getServerDirectory().resolve("recipebench-" + MODE + ".json");
            Files.writeString(out, new GsonBuilder().setPrettyPrinting().create().toJson(REPORT));
            LOG.info("RECIPEBENCH DONE -> {}", out);
        } catch (Exception e) { LOG.error("write failed", e); }
        server.halt(false);
    }
}
