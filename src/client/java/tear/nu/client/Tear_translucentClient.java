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
                }))));
    }

    /** 破片の親(root)が何かに乗っていれば Riftbound とみなす */
    private static boolean isRiftbound(Entity shard) {
        Entity root = shard.getVehicle();
        return root != null && root.getVehicle() != null;
    }

    private static boolean isShard(CustomModelData cmd) {
        if (cmd == null || cmd.floats().isEmpty()) return false;
        float f = cmd.floats().get(0);
        return f >= modelMin && f <= modelMax;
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

        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.getType() != EntityType.ITEM_DISPLAY) continue;

            SynchedEntityData data = e.getEntityData();
            var values = data.getNonDefaultValues();
            if (values == null) continue;

            for (var dv : values) {
                if (!(dv.value() instanceof ItemStack stack) || stack.isEmpty()) continue;

                CustomModelData cmd = stack.get(DataComponents.CUSTOM_MODEL_DATA);
                if (!isShard(cmd) || cmd.colors().isEmpty()) continue;

                int target = isRiftbound(e) ? riftPercent : normalPercent;
                if (target < 0) continue;

                int orig = cmd.colors().get(0);
                int newColor = (target << 16) | (orig & 0xFFFF);
                if (newColor == orig) continue;

                List<Integer> colors = new ArrayList<>(cmd.colors());
                colors.set(0, newColor);

                ItemStack copy = stack.copy();
                copy.set(DataComponents.CUSTOM_MODEL_DATA,
                    new CustomModelData(cmd.floats(), cmd.flags(), cmd.strings(), colors));

                EntityDataAccessor<ItemStack> acc =
                    (EntityDataAccessor<ItemStack>) (EntityDataAccessor<?>) dv.serializer().createAccessor(dv.id());
                data.set(acc, copy);
            }
        }
    }
}