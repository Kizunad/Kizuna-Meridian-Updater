package dev.kizuna.meridian.updater;

import dev.kizuna.meridian.updater.core.Manifest;
import dev.kizuna.meridian.updater.core.OfficialKey;
import dev.kizuna.meridian.updater.core.Updater;
import dev.kizuna.meridian.updater.core.UpdaterConfig;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

/** 公共入口：专用服务器上启动时查一遍、注册 /kizuna_update；客户端的事在 UpdaterClient。 */
public final class UpdaterMod implements ModInitializer {
    public static final String MOD_ID = "kizuna_meridian_updater";

    @Override
    public void onInitialize() {
        if (FabricLoader.getInstance().getEnvironmentType() == EnvType.SERVER) {
            ServerUpdater.initialize(config(), createUpdater(false, config().manifestUrl()));
        }
    }

    public static UpdaterConfig config() {
        return UpdaterConfig.load(FabricLoader.getInstance().getConfigDir());
    }

    /** 公钥写死在 OfficialKey，配置只能改清单地址。 */
    public static Updater createUpdater(boolean client, String manifestUrl) {
        String minecraft = FabricLoader.getInstance().getModContainer("minecraft")
                .map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse(null);
        return new Updater(FabricLoader.getInstance().getGameDir().resolve("mods"), manifestUrl,
                Manifest.publicKey(OfficialKey.ED25519_PUBLIC), client, minecraft);
    }
}
