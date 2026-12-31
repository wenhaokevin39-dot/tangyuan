package tangyuan.gl;

/**
 * Pure-logic math checks for HiZPyramid POT sizing, mip counts, VRAM byte estimates,
 * and gap-free integer footprint coverage across 6 common display resolutions.
 */
public final class HiZMathCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // prevPow2 checks
        check(HiZPyramid.prevPow2(-5) == 1, "prevPow2(-5)");
        check(HiZPyramid.prevPow2(0) == 1, "prevPow2(0)");
        check(HiZPyramid.prevPow2(1) == 1, "prevPow2(1)");
        check(HiZPyramid.prevPow2(2) == 2, "prevPow2(2)");
        check(HiZPyramid.prevPow2(3) == 2, "prevPow2(3)");
        check(HiZPyramid.prevPow2(512) == 512, "prevPow2(512)");
        check(HiZPyramid.prevPow2(1080) == 1024, "prevPow2(1080)");
        check(HiZPyramid.prevPow2(1920) == 1024, "prevPow2(1920)");
        check(HiZPyramid.prevPow2(2560) == 2048, "prevPow2(2560)");
        check(HiZPyramid.prevPow2(3840) == 2048, "prevPow2(3840)");

        // Width/height clamp & POT checks across 6 resolutions + extremes
        int[][] resolutions = {
            {854, 480},    // default MC window
            {1280, 720},   // 720p
            {1600, 900},   // 900p
            {1920, 1080},  // 1080p
            {2560, 1440},  // 1440p
            {3840, 2160},  // 4K
        };
        int[][] expectedHiZ = {
            {512, 256},
            {1024, 512},
            {1024, 512},
            {1024, 512},
            {1024, 512},
            {1024, 512},
        };
        int[] expectedMips = {10, 11, 11, 11, 11, 11};

        for (int i = 0; i < resolutions.length; i++) {
            int srcW = resolutions[i][0];
            int srcH = resolutions[i][1];
            int hw = HiZPyramid.computeHiZWidth(srcW);
            int hh = HiZPyramid.computeHiZHeight(srcH);
            check(hw == expectedHiZ[i][0], "width mismatch for " + srcW + "x" + srcH + ": " + hw);
            check(hh == expectedHiZ[i][1], "height mismatch for " + srcW + "x" + srcH + ": " + hh);
            check((hw & (hw - 1)) == 0 && (hh & (hh - 1)) == 0, "Hi-Z dims must be POT");

            int mips = HiZPyramid.computeMipLevels(hw, hh);
            check(mips == expectedMips[i], "mip mismatch for " + hw + "x" + hh + ": " + mips);
            // Final mip must be 1x1
            check(Math.max(1, hw >> (mips - 1)) == 1 && Math.max(1, hh >> (mips - 1)) == 1,
                    "final mip must be 1x1 for " + hw + "x" + hh + " mips=" + mips);

            long vram = HiZPyramid.computeVramBytes(hw, hh, mips);
            long manual = 0L;
            for (int m = 0; m < mips; m++) {
                manual += 4L * Math.max(1, hw >> m) * Math.max(1, hh >> m);
            }
            check(vram == manual && vram > 4L * hw * hh, "vram mismatch for " + hw + "x" + hh);

            // Verify gap-free, in-bounds integer footprint coverage on both axes
            verifyAxisCoverage(srcW, hw, "X@" + srcW + "x" + srcH);
            verifyAxisCoverage(srcH, hh, "Y@" + srcW + "x" + srcH);
        }

        // Exact VRAM check for 1024x512 (11 mips): sum = 2,796,204 bytes (~2.67 MiB)
        // 1024*512=524288, 512*256=131072, ..., 2*1=2, 1*1=1 => 699051 * 4 = 2796204
        check(HiZPyramid.computeVramBytes(1024, 512, 11) == 2_796_204L,
                "1024x512x11 VRAM bytes=" + HiZPyramid.computeVramBytes(1024, 512, 11));

        // Tiny window lower clamp
        check(HiZPyramid.computeHiZWidth(1) == 16 && HiZPyramid.computeHiZHeight(1) == 16, "min clamp 16x16");
        verifyAxisCoverage(10, 16, "upscale-10->16");
        verifyAxisCoverage(1, 16, "upscale-1->16");

        // Bit-exact verification of 2-pass shared-memory downsample against classic sequential chain
        verifyTwoPassDownsampleBitExact();

        System.out.println("HiZMathCheck: POT sizing, mip counts, VRAM bytes, gap-free coverage, and 2-pass bit-exact downsample passed");
    }

    private static void verifyTwoPassDownsampleBitExact() {
        int[][] dims = {
            {1024, 512},
            {512, 256},
            {64, 32},
            {32, 16},
            {16, 16},
            {16, 256},
            {256, 16},
        };
        java.util.Random rng = new java.util.Random(0x48695A31L);
        for (int[] d : dims) {
            int w = d[0], h = d[1];
            int mipCount = HiZPyramid.computeMipLevels(w, h);
            int[] mw = new int[mipCount];
            int[] mh = new int[mipCount];
            float[][] ref = new float[mipCount][];
            float[][] twoPass = new float[mipCount][];
            for (int m = 0; m < mipCount; m++) {
                mw[m] = Math.max(1, w >> m);
                mh[m] = Math.max(1, h >> m);
                ref[m] = new float[mw[m] * mh[m]];
                twoPass[m] = new float[mw[m] * mh[m]];
            }
            for (int i = 0; i < ref[0].length; i++) {
                float v = rng.nextFloat();
                ref[0][i] = v;
                twoPass[0][i] = v;
            }

            // Classic sequential reference mip chain
            for (int m = 1; m < mipCount; m++) {
                int pw = mw[m - 1], ph = mh[m - 1];
                int cw = mw[m], ch = mh[m];
                for (int y = 0; y < ch; y++) {
                    int y0 = Math.min(y << 1, ph - 1);
                    int y1 = Math.min(y0 + 1, ph - 1);
                    for (int x = 0; x < cw; x++) {
                        int x0 = Math.min(x << 1, pw - 1);
                        int x1 = Math.min(x0 + 1, pw - 1);
                        float d00 = ref[m - 1][y0 * pw + x0];
                        float d10 = ref[m - 1][y0 * pw + x1];
                        float d01 = ref[m - 1][y1 * pw + x0];
                        float d11 = ref[m - 1][y1 * pw + x1];
                        ref[m][y * cw + x] = Math.max(Math.max(d00, d10), Math.max(d01, d11));
                    }
                }
            }

            // Pass 0 simulation: 16x16 workgroups producing mips 0..4
            int wgX = w >> 4, wgY = h >> 4;
            float[][] sA0 = new float[16][16];
            float[][] sB0 = new float[8][8];
            for (int wy = 0; wy < wgY; wy++) {
                for (int wx = 0; wx < wgX; wx++) {
                    for (int ly = 0; ly < 16; ly++) {
                        for (int lx = 0; lx < 16; lx++) {
                            sA0[ly][lx] = twoPass[0][((wy << 4) + ly) * w + ((wx << 4) + lx)];
                        }
                    }
                    for (int ly = 0; ly < 8; ly++) {
                        for (int lx = 0; lx < 8; lx++) {
                            int x0 = lx << 1, y0 = ly << 1;
                            float v = Math.max(Math.max(sA0[y0][x0], sA0[y0][x0 + 1]),
                                               Math.max(sA0[y0 + 1][x0], sA0[y0 + 1][x0 + 1]));
                            twoPass[1][((wy << 3) + ly) * mw[1] + ((wx << 3) + lx)] = v;
                            sB0[ly][lx] = v;
                        }
                    }
                    for (int ly = 0; ly < 4; ly++) {
                        for (int lx = 0; lx < 4; lx++) {
                            int x0 = lx << 1, y0 = ly << 1;
                            float v = Math.max(Math.max(sB0[y0][x0], sB0[y0][x0 + 1]),
                                               Math.max(sB0[y0 + 1][x0], sB0[y0 + 1][x0 + 1]));
                            twoPass[2][((wy << 2) + ly) * mw[2] + ((wx << 2) + lx)] = v;
                            sA0[ly][lx] = v;
                        }
                    }
                    for (int ly = 0; ly < 2; ly++) {
                        for (int lx = 0; lx < 2; lx++) {
                            int x0 = lx << 1, y0 = ly << 1;
                            float v = Math.max(Math.max(sA0[y0][x0], sA0[y0][x0 + 1]),
                                               Math.max(sA0[y0 + 1][x0], sA0[y0 + 1][x0 + 1]));
                            twoPass[3][((wy << 1) + ly) * mw[3] + ((wx << 1) + lx)] = v;
                            sB0[ly][lx] = v;
                        }
                    }
                    twoPass[4][wy * mw[4] + wx] = Math.max(Math.max(sB0[0][0], sB0[0][1]),
                                                           Math.max(sB0[1][0], sB0[1][1]));
                }
            }

            // Pass 1 simulation: single 32x16 workgroup producing mips 5..mipCount-1
            if (mipCount > 5) {
                int w4 = wgX, h4 = wgY;
                float[][] sA = new float[16][32];
                float[][] sB = new float[8][16];
                int prevW = w4, prevH = h4;
                for (int m = 5; m < mipCount; m++) {
                    int cw = Math.max(1, prevW >> 1);
                    int ch = Math.max(1, prevH >> 1);
                    check(cw == mw[m] && ch == mh[m], "Pass 1 dim mismatch @" + w + "x" + h + " mip " + m);
                    for (int ly = 0; ly < ch; ly++) {
                        int y0 = Math.min(ly << 1, prevH - 1);
                        int y1 = Math.min(y0 + 1, prevH - 1);
                        for (int lx = 0; lx < cw; lx++) {
                            int x0 = Math.min(lx << 1, prevW - 1);
                            int x1 = Math.min(x0 + 1, prevW - 1);
                            float v;
                            if (m == 5) {
                                v = Math.max(
                                        Math.max(twoPass[4][y0 * prevW + x0], twoPass[4][y0 * prevW + x1]),
                                        Math.max(twoPass[4][y1 * prevW + x0], twoPass[4][y1 * prevW + x1]));
                                sA[ly][lx] = v;
                            } else if ((m & 1) == 0) {
                                v = Math.max(Math.max(sA[y0][x0], sA[y0][x1]), Math.max(sA[y1][x0], sA[y1][x1]));
                                if (m < 10) sB[ly][lx] = v;
                            } else {
                                v = Math.max(Math.max(sB[y0][x0], sB[y0][x1]), Math.max(sB[y1][x0], sB[y1][x1]));
                                sA[ly][lx] = v;
                            }
                            twoPass[m][ly * cw + lx] = v;
                        }
                    }
                    prevW = cw;
                    prevH = ch;
                }
            }

            // Bit-exact comparison on every texel of every mip
            for (int m = 0; m < mipCount; m++) {
                for (int i = 0; i < ref[m].length; i++) {
                    int bRef = Float.floatToRawIntBits(ref[m][i]);
                    int bTwo = Float.floatToRawIntBits(twoPass[m][i]);
                    check(bRef == bTwo,
                            "Bit mismatch @" + w + "x" + h + " mip=" + m + " idx=" + i
                                    + " ref=" + ref[m][i] + " twoPass=" + twoPass[m][i]);
                }
            }
        }
    }

    private static void verifyAxisCoverage(int srcSize, int dstSize, String label) {
        boolean[] covered = new boolean[srcSize];
        int prevStart = 0;
        for (int dst = 0; dst < dstSize; dst++) {
            int p0 = HiZPyramid.footprintStart(dst, srcSize, dstSize);
            int p1 = HiZPyramid.footprintEndInclusive(dst, srcSize, dstSize);
            check(p0 >= 0 && p0 < srcSize, label + " p0 OOB: " + p0 + " dst=" + dst);
            check(p1 >= p0 && p1 < srcSize, label + " p1 OOB: " + p1 + " p0=" + p0 + " dst=" + dst);
            check(p0 >= prevStart, label + " non-monotonic p0: " + p0 + " < " + prevStart);
            prevStart = p0;
            for (int s = p0; s <= p1; s++) {
                covered[s] = true;
            }
        }
        for (int s = 0; s < srcSize; s++) {
            check(covered[s], label + " uncovered source texel " + s + " of " + srcSize);
        }
    }
}
