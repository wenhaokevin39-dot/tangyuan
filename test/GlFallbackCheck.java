package tangyuan.gl;

import tangyuan.api.TangyuanEngine;

/**
 * Offline unit test for GlCapabilitiesGuard evaluation logic, state transitions,
 * and TangyuanEngine public API fallback gating.
 */
public final class GlFallbackCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) {
        try {
            // 1. Pure evaluate: supported when GL 4.3+ and SSBO bindings >= 8
            check(GlCapabilitiesGuard.evaluate(true, 8, "4.3.0", "GPU") == null,
                    "Expected null (supported) for GL 4.3 with 8 SSBO bindings");

            // 2. Pure evaluate: unsupported when OpenGL 4.3 is false
            String noGl43 = GlCapabilitiesGuard.evaluate(false, 8, "4.1 ATI-4.8.15", "Apple M1");
            check(noGl43 != null && noGl43.contains("OpenGL 4.3+") && noGl43.contains("4.1 ATI-4.8.15"),
                    "Unexpected reason for !openGl43: " + noGl43);

            // 3. Pure evaluate: unsupported when SSBO bindings < 8
            String lowSsbo = GlCapabilitiesGuard.evaluate(true, 4, "4.3.0 Mesa", "OldIntel");
            check(lowSsbo != null && lowSsbo.contains("SSBO") && lowSsbo.contains("4"),
                    "Unexpected reason for low SSBO bindings: " + lowSsbo);

            // 4. Synthetic UNSUPPORTED state
            GlCapabilitiesGuard.setForTest(false, 0, "4.1", "macOS");
            check(!GlCapabilitiesGuard.isSupported(), "isSupported() must be false when UNSUPPORTED");
            check(GlCapabilitiesGuard.isUnsupported(), "isUnsupported() must be true when UNSUPPORTED");
            check(!TangyuanEngine.isGpuSupported(), "TangyuanEngine.isGpuSupported() must be false when UNSUPPORTED");
            check(!TangyuanEngine.isEngineEnabled(), "TangyuanEngine.isEngineEnabled() must be false when UNSUPPORTED");
            check(!TangyuanEngine.unsupportedReason().isEmpty(), "unsupportedReason() must be non-empty when UNSUPPORTED");
            check("4.1".equals(GlCapabilitiesGuard.detectedVersionOrUnknown()),
                    "detectedVersionOrUnknown() mismatch: " + GlCapabilitiesGuard.detectedVersionOrUnknown());
            check("macOS".equals(GlCapabilitiesGuard.detectedRendererOrUnknown()),
                    "detectedRendererOrUnknown() mismatch: " + GlCapabilitiesGuard.detectedRendererOrUnknown());

            // 5. Synthetic SUPPORTED state
            GlCapabilitiesGuard.setForTest(true, 16, "4.6.0", "RTX");
            check(GlCapabilitiesGuard.isSupported(), "isSupported() must be true when SUPPORTED");
            check(!GlCapabilitiesGuard.isUnsupported(), "isUnsupported() must be false when SUPPORTED");
            check(TangyuanEngine.isGpuSupported(), "TangyuanEngine.isGpuSupported() must be true when SUPPORTED");
            check(TangyuanEngine.unsupportedReason().isEmpty(), "unsupportedReason() must be empty when SUPPORTED");
            check("4.6.0".equals(GlCapabilitiesGuard.detectedVersionOrUnknown()),
                    "detectedVersionOrUnknown() mismatch: " + GlCapabilitiesGuard.detectedVersionOrUnknown());
            check("RTX".equals(GlCapabilitiesGuard.detectedRendererOrUnknown()),
                    "detectedRendererOrUnknown() mismatch: " + GlCapabilitiesGuard.detectedRendererOrUnknown());

            // 6. resetForTest restores UNKNOWN cleanly
            GlCapabilitiesGuard.resetForTest();
            check("unknown".equals(GlCapabilitiesGuard.detectedVersionOrUnknown()),
                    "resetForTest must restore detectedVersion to unknown");
            check("unknown".equals(GlCapabilitiesGuard.detectedRendererOrUnknown()),
                    "resetForTest must restore detectedRenderer to unknown");
            check(GlCapabilitiesGuard.unsupportedReason().isEmpty(),
                    "resetForTest must clear unsupportedReason");

            System.out.println("GlFallbackCheck PASSED: evaluate(), UNSUPPORTED/SUPPORTED gating, and reset verified");
        } finally {
            GlCapabilitiesGuard.resetForTest();
        }
    }
}
