package tangyuan.gui;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import me.jellysquid.mods.sodium.client.gui.options.Option;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpl;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;
import me.jellysquid.mods.sodium.client.gui.options.control.Control;
import me.jellysquid.mods.sodium.client.gui.options.control.CyclingControl;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import tangyuan.Settings;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.IrisResidentBackend;
import tangyuan.gl.ParticleGpuPipeline;

/**
 * Offline unit test for EmbeddiumSettingsIntegration, live parent-child predicates,
 * clampStep8 rounding, raw config getters, and zh_cn/en_us lang file parity.
 */
public final class EmbeddiumSettingsCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> OptionImpl<Void, T> findOption(Map<String, Option<?>> map, String path) {
        Option<?> opt = map.get(path);
        check(opt != null, "Missing option: tangyuan:" + path);
        return (OptionImpl<Void, T>) opt;
    }

    private static String extractTranslatableKey(Component c) {
        check(c != null, "Component must not be null");
        if (c.m_214077_() instanceof TranslatableContents tc) {
            return tc.m_237508_();
        }
        throw new AssertionError("Expected TranslatableContents, got: " + c.m_214077_());
    }

    private static Map<String, String> loadLang(Path path) throws Exception {
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        check(!raw.startsWith("\uFEFF"), "Lang file must not contain UTF-8 BOM: " + path);
        JsonObject obj = new Gson().fromJson(raw, JsonObject.class);
        check(obj != null && obj.size() > 0, "Lang file parsed empty: " + path);
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
            check(e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isString(),
                    "Lang value must be string for key " + e.getKey() + " in " + path);
            String val = e.getValue().getAsString();
            check(!val.isBlank(), "Lang value must be non-empty for key " + e.getKey() + " in " + path);
            out.put(e.getKey(), val);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length > 0 ? Path.of(args[0]) : Path.of(".");

        // 1. Structure & uniqueness check
        List<OptionPage> pages = EmbeddiumSettingsIntegration.buildPages();
        check(pages.size() == 2, "Expected 2 OptionPages, got " + pages.size());

        OptionPage p0 = pages.get(0);
        OptionPage p1 = pages.get(1);
        check("tangyuan".equals(p0.getId().getModId()) && "pipeline".equals(p0.getId().getPath()),
                "Page 0 id mismatch: " + p0.getId());
        check(p0.getGroups().size() == 3, "Page 0 expected 3 groups, got " + p0.getGroups().size());
        check(p0.getOptions().size() == 11, "Page 0 expected 11 options, got " + p0.getOptions().size());

        check("tangyuan".equals(p1.getId().getModId()) && "shaders".equals(p1.getId().getPath()),
                "Page 1 id mismatch: " + p1.getId());
        check(p1.getGroups().size() == 2, "Page 1 expected 2 groups, got " + p1.getGroups().size());
        check(p1.getOptions().size() == 7, "Page 1 expected 7 options, got " + p1.getOptions().size());

        Map<String, Option<?>> byPath = new HashMap<>();
        Set<String> requiredKeys = new HashSet<>();
        for (OptionPage page : pages) {
            requiredKeys.add(extractTranslatableKey(page.getName()));
            for (Option<?> opt : page.getOptions()) {
                check("tangyuan".equals(opt.getId().getModId()),
                        "Option modId must be tangyuan: " + opt.getId());
                String path = opt.getId().getPath();
                check(byPath.put(path, opt) == null, "Duplicate option id: tangyuan:" + path);
                requiredKeys.add(extractTranslatableKey(opt.getName()));
                requiredKeys.add(extractTranslatableKey(opt.getTooltip()));
                Control<?> ctrl = opt.getControl();
                if (ctrl instanceof CyclingControl<?> cc) {
                    for (Component label : cc.getNames()) {
                        requiredKeys.add(extractTranslatableKey(label));
                    }
                }
            }
        }
        check(byPath.size() == 18, "Expected 18 unique options, got " + byPath.size());
        requiredKeys.add("tangyuan.options.unit.blocks");
        requiredKeys.add("tangyuan.fallback.chat_notice");
        requiredKeys.add("tangyuan.options.enabled.unsupported_tooltip");
        requiredKeys.add("tangyuan.options.particle_gpu.yielded_tooltip");

        // 2. Live parent-child isAvailable() predicate checks
        OptionImpl<Void, Boolean> enabledOpt = findOption(byPath, "enabled");
        OptionImpl<Void, Settings.VanillaMode> vanillaModeOpt = findOption(byPath, "vanilla_mode");
        OptionImpl<Void, Boolean> armorStandOpt = findOption(byPath, "armor_stand_cache");
        OptionImpl<Void, Boolean> bannerOpt = findOption(byPath, "banner_cache");
        OptionImpl<Void, Boolean> particleGpuOpt = findOption(byPath, "particle_gpu");
        OptionImpl<Void, Boolean> hizOpt = findOption(byPath, "hiz_occlusion");
        OptionImpl<Void, Boolean> hizAsyncOpt = findOption(byPath, "hiz_async_entity_cull");
        OptionImpl<Void, Boolean> shaderInstOpt = findOption(byPath, "shader_instancing");
        OptionImpl<Void, Boolean> shaderShadowOpt = findOption(byPath, "shader_shadow_instancing");
        OptionImpl<Void, Boolean> shaderFastBindOpt = findOption(byPath, "shader_fast_bind");
        OptionImpl<Void, Boolean> shaderParticleOpt = findOption(byPath, "shader_particle_gpu");
        OptionImpl<Void, Boolean> shaderHiZOpt = findOption(byPath, "shader_hiz_occlusion");
        OptionImpl<Void, Boolean> shadowCullOpt = findOption(byPath, "shadow_cull");
        OptionImpl<Void, Integer> shadowDistOpt = findOption(byPath, "shadow_entity_max_dist");

        // Baseline: turn all parents ON
        enabledOpt.setValue(true);
        vanillaModeOpt.setValue(Settings.VanillaMode.ALL);
        particleGpuOpt.setValue(true);
        hizOpt.setValue(true);
        shaderInstOpt.setValue(true);
        shadowCullOpt.setValue(true);
        for (Option<?> opt : byPath.values()) {
            check(opt.isAvailable(), "Expected option available when all parents ON: " + opt.getId());
        }

        // enabled=false disables all other 17 options across both pages
        enabledOpt.setValue(false);
        check(enabledOpt.isAvailable(), "enabled itself must remain available");
        for (Map.Entry<String, Option<?>> e : byPath.entrySet()) {
            if ("enabled".equals(e.getKey())) continue;
            check(!e.getValue().isAvailable(),
                    "Expected option disabled when enabled=false: " + e.getKey());
        }
        // enabled=true re-enables all 17
        enabledOpt.setValue(true);
        for (Option<?> opt : byPath.values()) {
            check(opt.isAvailable(), "Expected option re-enabled when enabled=true: " + opt.getId());
        }

        // vanilla_mode=OFF disables armor_stand_cache and banner_cache
        vanillaModeOpt.setValue(Settings.VanillaMode.OFF);
        check(!armorStandOpt.isAvailable(), "armor_stand_cache must be disabled when vanilla_mode=OFF");
        check(!bannerOpt.isAvailable(), "banner_cache must be disabled when vanilla_mode=OFF");
        vanillaModeOpt.setValue(Settings.VanillaMode.PILOT);
        check(armorStandOpt.isAvailable() && bannerOpt.isAvailable(),
                "armor_stand_cache and banner_cache must be available when vanilla_mode=PILOT");

        // hiz_occlusion=false disables hiz_async_entity_cull (Page 1) AND shader_hiz_occlusion (Page 2)
        hizOpt.setValue(false);
        check(!hizAsyncOpt.isAvailable(), "hiz_async_entity_cull must be disabled when hiz_occlusion=false");
        check(!shaderHiZOpt.isAvailable(), "shader_hiz_occlusion must be disabled when hiz_occlusion=false");
        hizOpt.setValue(true);
        check(hizAsyncOpt.isAvailable() && shaderHiZOpt.isAvailable(),
                "hiz children must re-enable when hiz_occlusion=true");

        // particle_gpu=false disables shader_particle_gpu (Page 2)
        particleGpuOpt.setValue(false);
        check(!shaderParticleOpt.isAvailable(), "shader_particle_gpu must be disabled when particle_gpu=false");
        particleGpuOpt.setValue(true);
        check(shaderParticleOpt.isAvailable(), "shader_particle_gpu must re-enable when particle_gpu=true");

        // shader_instancing=false disables shader_shadow_instancing and shader_fast_bind,
        // while leaving shadow_cull and shader_particle_gpu available
        shaderInstOpt.setValue(false);
        check(!shaderShadowOpt.isAvailable(), "shader_shadow_instancing must be disabled when shader_instancing=false");
        check(!shaderFastBindOpt.isAvailable(), "shader_fast_bind must be disabled when shader_instancing=false");
        check(shadowCullOpt.isAvailable(), "shadow_cull must stay available when shader_instancing=false");
        check(shaderParticleOpt.isAvailable(), "shader_particle_gpu must stay available when shader_instancing=false");
        shaderInstOpt.setValue(true);
        check(shaderShadowOpt.isAvailable() && shaderFastBindOpt.isAvailable(),
                "shader_instancing children must re-enable");

        // shadow_cull=false disables shadow_entity_max_dist
        shadowCullOpt.setValue(false);
        check(!shadowDistOpt.isAvailable(), "shadow_entity_max_dist must be disabled when shadow_cull=false");
        shadowCullOpt.setValue(true);
        check(shadowDistOpt.isAvailable(), "shadow_entity_max_dist must re-enable when shadow_cull=true");

        // Verify SliderControl is constructed properly
        check(shadowDistOpt.getControl() instanceof SliderControl, "shadow_entity_max_dist must use SliderControl");

        // 3. clampStep8 edge cases
        check(EmbeddiumSettingsIntegration.clampStep8(16) == 16, "clampStep8(16) != 16");
        check(EmbeddiumSettingsIntegration.clampStep8(48) == 48, "clampStep8(48) != 48");
        check(EmbeddiumSettingsIntegration.clampStep8(50) == 48, "clampStep8(50) != 48");
        check(EmbeddiumSettingsIntegration.clampStep8(52) == 56, "clampStep8(52) != 56");
        check(EmbeddiumSettingsIntegration.clampStep8(0) == 16, "clampStep8(0) != 16");
        check(EmbeddiumSettingsIntegration.clampStep8(999) == 256, "clampStep8(999) != 256");

        // 4. Lang file parity & completeness
        Path langDir = root.resolve("resources/assets/tangyuan/lang");
        Map<String, String> zh = loadLang(langDir.resolve("zh_cn.json"));
        Map<String, String> en = loadLang(langDir.resolve("en_us.json"));

        Set<String> zhKeys = new TreeSet<>(zh.keySet());
        Set<String> enKeys = new TreeSet<>(en.keySet());
        check(zhKeys.equals(enKeys), "zh_cn/en_us key mismatch! zh-en="
                + diff(zhKeys, enKeys) + " en-zh=" + diff(enKeys, zhKeys));

        Set<String> missingZh = diff(requiredKeys, zhKeys);
        check(missingZh.isEmpty(), "Missing translation keys in zh_cn/en_us: " + missingZh);

        // 5. Raw config getters remain true even when parent toggle is OFF via setRuntimeEnabled(false)
        HiZPyramid.setRuntimeShaderEnabled(true);
        HiZPyramid.setRuntimeEnabled(false);
        check(!HiZPyramid.isShaderHiZEnabled(), "compound HiZ shader getter must be false when parent OFF");
        check(HiZPyramid.isShaderHiZConfigured(), "raw HiZ shader getter must remain true when parent OFF");
        HiZPyramid.setRuntimeEnabled(true);

        ParticleGpuPipeline.setRuntimeShaderEnabled(true);
        ParticleGpuPipeline.setRuntimeEnabled(false);
        check(!ParticleGpuPipeline.isShaderParticleEnabled(), "compound particle shader getter must be false when parent OFF");
        check(ParticleGpuPipeline.isShaderParticleConfigured(), "raw particle shader getter must remain true when parent OFF");
        ParticleGpuPipeline.setRuntimeEnabled(true);

        IrisResidentBackend.setRuntimeShadowEnabled(true);
        IrisResidentBackend.setRuntimeFastBindEnabled(true);
        IrisResidentBackend.setRuntimeEnabled(false);
        check(!IrisResidentBackend.isShadowPassEnabled(), "compound shadow pass getter must be false when parent OFF");
        check(!IrisResidentBackend.isFastBindEnabled(), "compound fast bind getter must be false when parent OFF");
        check(IrisResidentBackend.isShadowPassConfigured(), "raw shadow pass getter must remain true when parent OFF");
        check(IrisResidentBackend.isFastBindConfigured(), "raw fast bind getter must remain true when parent OFF");
        IrisResidentBackend.setRuntimeEnabled(true);

        // 6. OpenGL < 4.3 unsupported guard disables all 18 options
        GlCapabilitiesGuard.setForTest(false, 0, "4.1 ATI-4.8.15", "Apple M1");
        try {
            for (Option<?> opt : byPath.values()) {
                check(!opt.isAvailable(),
                        "Expected option disabled when OpenGL < 4.3: " + opt.getId());
            }
            List<OptionPage> unsupportedPages = EmbeddiumSettingsIntegration.buildPages();
            Option<?> uEnabled = unsupportedPages.get(0).getOptions().get(0);
            check("tangyuan.options.enabled.unsupported_tooltip".equals(extractTranslatableKey(uEnabled.getTooltip())),
                    "Expected unsupported tooltip key when OpenGL < 4.3");
        } finally {
            GlCapabilitiesGuard.resetForTest();
        }

        System.out.println("EmbeddiumSettingsCheck PASSED: 2 pages, 18 options, " + zhKeys.size() + " lang keys verified");
    }

    private static Set<String> diff(Set<String> a, Set<String> b) {
        Set<String> d = new TreeSet<>(a);
        d.removeAll(b);
        return d;
    }
}
