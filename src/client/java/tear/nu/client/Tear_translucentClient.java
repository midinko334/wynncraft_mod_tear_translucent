package tear.nu.client;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomModelData;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

public class Tear_translucentClient implements ClientModInitializer {
    private static final float DEFAULT_MODEL_MIN = 795056f;
    private static final float DEFAULT_MODEL_MAX = 795157f;
    private static volatile float modelMin = DEFAULT_MODEL_MIN;
    private static volatile float modelMax = DEFAULT_MODEL_MAX;
    private static final int DEFAULT_PERCENT = 85;
    private static final float BIG_MODEL_MIN = 100000f;
    private static final int MIN_GROUP_SIZE = 20;

    private record Candidate(Entity entity, SynchedEntityData.DataValue<?> dv,
                             ItemStack stack, CustomModelData cmd) {}

    /** -1 = 書き換えない、0〜100 = 透明度(%)。100で完全に透明 */
    private static volatile int normalPercent = DEFAULT_PERCENT;
    private static volatile int riftPercent = DEFAULT_PERCENT;

    private static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("tear_translucent.properties");
    }

    private static int clamp(int v) {
        return Math.max(-1, Math.min(100, v));
    }

    private static void loadConfig() {
        Path p = configPath();
        if (!Files.exists(p)) {
            saveConfig();
            return;
        }
        try (Reader r = Files.newBufferedReader(p)) {
            Properties props = new Properties();
            props.load(r);
            normalPercent = clamp(Integer.parseInt(
                props.getProperty("transparency", String.valueOf(DEFAULT_PERCENT)).trim()));
            riftPercent = clamp(Integer.parseInt(
                props.getProperty("riftbound_transparency", String.valueOf(normalPercent)).trim()));
            modelMin = Float.parseFloat(
                props.getProperty("model_min", String.valueOf((long) DEFAULT_MODEL_MIN)).trim());
            modelMax = Float.parseFloat(
                props.getProperty("model_max", String.valueOf((long) DEFAULT_MODEL_MAX)).trim());
        } catch (IOException | NumberFormatException e) {
            modelMin = DEFAULT_MODEL_MIN;
            modelMax = DEFAULT_MODEL_MAX;
            normalPercent = DEFAULT_PERCENT;
            riftPercent = DEFAULT_PERCENT;
        }
    }

    private static void saveConfig() {
        Properties props = new Properties();
        props.setProperty("transparency", String.valueOf(normalPercent));
        props.setProperty("riftbound_transparency", String.valueOf(riftPercent));
        props.setProperty("model_min", String.valueOf((long) modelMin));
        props.setProperty("model_max", String.valueOf((long) modelMax));
        try (Writer w = Files.newBufferedWriter(configPath())) {
            props.store(w, "Dimensional Tear transparency: 0-100 (100 = invisible), -1 = off");
        } catch (IOException ignored) {
        }
    }

    private static String fmt(int v) {
        return v < 0 ? "off" : v + "%";
    }

    @Override
    public void onInitializeClient() {
        loadConfig();
        ClientTickEvents.END_CLIENT_TICK.register(Tear_translucentClient::onTick);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommandManager.literal("teartrans")
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Component.literal(
                        "teartrans: normal=" + fmt(normalPercent) + " riftbound=" + fmt(riftPercent)));
                    return 1;
                })
                // /teartrans off, /teartrans <0-100>  → 通常時
                .then(ClientCommandManager.literal("off").executes(ctx -> {
                    normalPercent = -1;
                    saveConfig();
                    ctx.getSource().sendFeedback(Component.literal("teartrans: normal=off"));
                    return 1;
                }))
                .then(ClientCommandManager.argument("percent", IntegerArgumentType.integer(0, 100))
                    .executes(ctx -> {
                        normalPercent = IntegerArgumentType.getInteger(ctx, "percent");
                        saveConfig();
                        ctx.getSource().sendFeedback(Component.literal("teartrans: normal=" + normalPercent + "%"));
                        return 1;
                    }))
                // /teartrans rift off, /teartrans rift <0-100>  → Riftbound時
                .then(ClientCommandManager.literal("rift")
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        riftPercent = -1;
                        saveConfig();
                        ctx.getSource().sendFeedback(Component.literal("teartrans: riftbound=off"));
                        return 1;
                    }))
                    .then(ClientCommandManager.argument("percent", IntegerArgumentType.integer(0, 100))
                        .executes(ctx -> {
                            riftPercent = IntegerArgumentType.getInteger(ctx, "percent");
                            saveConfig();
                            ctx.getSource().sendFeedback(Component.literal("teartrans: riftbound=" + riftPercent + "%"));
                            return 1;
                        })))
                // /teartrans info  → 判定の確認用
                .then(ClientCommandManager.literal("info").executes(ctx -> {
                    for (String line : describe(Minecraft.getInstance())) {
                        ctx.getSource().sendFeedback(Component.literal(line));
                    }
                    return 1;
                }))
                .then(ClientCommandManager.literal("dump").executes(ctx -> {
                    dump(Minecraft.getInstance(), c -> ctx.getSource().sendFeedback(c));
                    return 1;
                }))
            ));
    }

    /** 破片の親(root)が何かに乗っていれば Riftbound とみなす */
    private static boolean isRiftbound(Entity shard) {
        Entity root = shard.getVehicle();
        return root != null && root.getVehicle() != null;
    }

    private static boolean isShard(CustomModelData cmd) {
        return cmd != null && !cmd.floats().isEmpty() && !cmd.colors().isEmpty()
            && cmd.floats().get(0) >= BIG_MODEL_MIN;
    }

    private static List<String> describe(Minecraft mc) {
        List<String> out = new ArrayList<>();
        if (mc.level == null || mc.player == null) return out;
        out.add("player id=" + mc.player.getId());

        Set<Integer> seen = new LinkedHashSet<>();
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.getType() != EntityType.ITEM_DISPLAY) continue;
            var values = e.getEntityData().getNonDefaultValues();
            if (values == null) continue;
            for (var dv : values) {
                if (dv.value() instanceof ItemStack s && !s.isEmpty()
                        && isShard(s.get(DataComponents.CUSTOM_MODEL_DATA))) {
                    Entity root = e.getVehicle();
                    if (root != null && seen.add(root.getId())) {
                        Entity rv = root.getVehicle();
                        out.add("tear root id=" + root.getId()
                            + " vehicle=" + (rv == null ? "none"
                                : rv.getId() + " (" + rv.getType().toShortString()
                                  + (rv == mc.player ? ", = you" : "") + ")")
                            + " -> " + (isRiftbound(e) ? "riftbound" : "normal"));
                    }
                }
            }
        }
        if (seen.isEmpty()) out.add("tear shards not found nearby");
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void onTick(Minecraft mc) {
        if (mc.level == null || (normalPercent < 0 && riftPercent < 0)) return;

        List<Candidate> cands = new ArrayList<>();
        java.util.Map<Integer, Integer> perRoot = new java.util.HashMap<>();

        // 1周目：候補を集めて、親ごとの個数を数える
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.getType() != EntityType.ITEM_DISPLAY) continue;
            Entity root = e.getVehicle();
            if (root == null) continue;

            var values = e.getEntityData().getNonDefaultValues();
            if (values == null) continue;

            for (var dv : values) {
                if (!(dv.value() instanceof ItemStack stack) || stack.isEmpty()) continue;
                CustomModelData cmd = stack.get(DataComponents.CUSTOM_MODEL_DATA);
                if (!isShard(cmd)) continue;
                cands.add(new Candidate(e, dv, stack, cmd));
                perRoot.merge(root.getId(), 1, Integer::sum);
            }
        }

        // 2周目：一定数以上まとまっているものだけ書き換える
        for (Candidate c : cands) {
            if (perRoot.getOrDefault(c.entity().getVehicle().getId(), 0) < MIN_GROUP_SIZE) continue;

            int target = isRiftbound(c.entity()) ? riftPercent : normalPercent;
            if (target < 0) continue;

            int orig = c.cmd().colors().get(0);
            int newColor = (target << 16) | (orig & 0xFFFF);
            if (newColor == orig) continue;

            List<Integer> colors = new ArrayList<>(c.cmd().colors());
            colors.set(0, newColor);

            ItemStack copy = c.stack().copy();
            copy.set(DataComponents.CUSTOM_MODEL_DATA,
                new CustomModelData(c.cmd().floats(), c.cmd().flags(), c.cmd().strings(), colors));

            EntityDataAccessor<ItemStack> acc = (EntityDataAccessor<ItemStack>)
                (EntityDataAccessor<?>) c.dv().serializer().createAccessor(c.dv().id());
            c.entity().getEntityData().set(acc, copy);
        }
    }

    private static void dump(Minecraft mc, java.util.function.Consumer<Component> chat) {
        if (mc.level == null || mc.player == null) return;
        java.util.Map<String, double[]> groups = new java.util.TreeMap<>();
        int shown = 0;

        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.getType() != EntityType.ITEM_DISPLAY) continue;
            if (e.distanceToSqr(mc.player) > 30 * 30) continue;

            String item = "-";
            var values = e.getEntityData().getNonDefaultValues();
            if (values != null) {
                for (var dv : values) {
                    if (dv.value() instanceof ItemStack s && !s.isEmpty()) {
                        item = s.getItem() + " " + s.getComponentsPatch();
                        CustomModelData cmd = s.get(DataComponents.CUSTOM_MODEL_DATA);
                        if (cmd != null && !cmd.floats().isEmpty()) {
                            double f = cmd.floats().get(0);
                            String key = (f >= 100000 ? "大(100000以上)" : "小") + " colors=" + cmd.colors();
                            double[] g = groups.computeIfAbsent(key,
                                k -> new double[]{0, Double.MAX_VALUE, -Double.MAX_VALUE});
                            g[0]++;
                            g[1] = Math.min(g[1], f);
                            g[2] = Math.max(g[2], f);
                        }
                    }
                }
            }

            System.out.println("[teardump] " + String.format(
                "id=%d pos=(%.2f, %.2f, %.2f) vehicle=%s item=%s",
                e.getId(), e.getX(), e.getY(), e.getZ(),
                e.getVehicle() != null ? String.valueOf(e.getVehicle().getId()) : "none",
                item));
            shown++;
        }

        chat.accept(Component.literal("item_display " + shown + "件 (詳細は latest.log)"));
        for (var en : groups.entrySet()) {
            double[] g = en.getValue();
            chat.accept(Component.literal(String.format(
                "%s : %d件 floats=%.0f〜%.0f", en.getKey(), (int) g[0], g[1], g[2])));
        }
    }
}