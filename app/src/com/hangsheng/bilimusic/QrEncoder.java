package com.hangsheng.bilimusic;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 QR 码编码器（Byte 模式，纠错等级 M，版本 1-10）。
 *
 * 车机上没有第三方库可用，所以这里按 ISO/IEC 18004 自行实现：
 *  1. 数据编码：Byte 模式 + 长度指示符 + 结束符 + 填充字节
 *  2. Reed-Solomon 纠错（GF(256)，本原多项式 0x11D）
 *  3. 分块交织
 *  4. 功能图案（定位、校正、时钟）+ 数据蛇形填充
 *  5. 8 种掩码逐一评估惩罚分，取最优
 *  6. 格式信息（版本 7 起还有版本信息）
 *
 * 仅用于显示扫码登录二维码，容量需求很小（几十字节）。
 */
public final class QrEncoder {

    /** 各版本在纠错等级 M 下的「数据码字」总数。索引 0 占位。 */
    private static final int[] DATA_CODEWORDS = {
            0, 16, 28, 44, 64, 86, 108, 124, 154, 182, 216
    };

    /** 各版本在纠错等级 M 下的「每块纠错码字」数。 */
    private static final int[] EC_CODEWORDS_PER_BLOCK = {
            0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26
    };

    /** 各版本在纠错等级 M 下的「数据块」数。 */
    private static final int[] NUM_BLOCKS = {
            0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5
    };

    /** 纠错等级 M 的格式位（用于格式信息）。 */
    private static final int EC_FORMAT_BITS = 0b00;

    /** 各版本校正图案中心坐标。 */
    private static final int[][] ALIGNMENT = {
            {},
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50}
    };

    private static final int MAX_VERSION = 10;

    private int version;
    private int size;
    private boolean[][] modules;
    private boolean[][] isFunction;

    private QrEncoder() {
    }

    /**
     * 生成 QR 矩阵。
     *
     * @param text  要编码的内容（UTF-8 字节）
     * @param margin 静区宽度（模块数），标准为 4
     * @return true 表示深色模块
     */
    public static boolean[][] encode(String text, int margin) {
        byte[] data;
        try {
            data = text.getBytes("UTF-8");
        } catch (Exception e) {
            data = text.getBytes();
        }

        int ver = chooseVersion(data.length);
        if (ver < 0) {
            throw new IllegalArgumentException("内容过长，超出 QR 版本 " + MAX_VERSION + " 容量");
        }

        QrEncoder qr = new QrEncoder();
        qr.version = ver;
        qr.size = ver * 4 + 17;
        qr.modules = new boolean[qr.size][qr.size];
        qr.isFunction = new boolean[qr.size][qr.size];

        byte[] allCodewords = qr.buildCodewords(data);
        qr.drawFunctionPatterns();
        qr.drawCodewords(allCodewords);
        qr.applyBestMask();

        return qr.withMargin(margin);
    }

    // ------------------------------------------------------------ 容量

    private static int chooseVersion(int dataLen) {
        for (int v = 1; v <= MAX_VERSION; v++) {
            // 模式指示 4 bit；长度指示：v1-9 为 8 bit，v10+ 为 16 bit
            int countBits = v <= 9 ? 8 : 16;
            int capacityBits = DATA_CODEWORDS[v] * 8;
            int needBits = 4 + countBits + dataLen * 8;
            if (needBits <= capacityBits) {
                return v;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------ 数据编码

    private byte[] buildCodewords(byte[] data) {
        int capacityBits = DATA_CODEWORDS[version] * 8;
        BitBuffer bb = new BitBuffer();

        // Byte 模式
        bb.append(0b0100, 4);
        bb.append(data.length, version <= 9 ? 8 : 16);
        for (byte b : data) {
            bb.append(b & 0xFF, 8);
        }

        // 结束符（最多 4 位 0）
        int terminator = Math.min(4, capacityBits - bb.size());
        bb.append(0, terminator);

        // 补齐到字节边界
        while (bb.size() % 8 != 0) {
            bb.append(0, 1);
        }

        // 交替填充字节
        int padIndex = 0;
        while (bb.size() < capacityBits) {
            bb.append((padIndex & 1) == 0 ? 0xEC : 0x11, 8);
            padIndex++;
        }

        byte[] dataCodewords = bb.toBytes();

        // 分块
        int numBlocks = NUM_BLOCKS[version];
        int ecLen = EC_CODEWORDS_PER_BLOCK[version];
        int totalData = DATA_CODEWORDS[version];
        int numLongBlocks = totalData % numBlocks;
        int shortLen = totalData / numBlocks;

        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] ecBlocks = new byte[numBlocks][];

        int offset = 0;
        for (int i = 0; i < numBlocks; i++) {
            int len = shortLen + (i >= numBlocks - numLongBlocks ? 1 : 0);
            byte[] block = new byte[len];
            System.arraycopy(dataCodewords, offset, block, 0, len);
            offset += len;
            dataBlocks[i] = block;
            ecBlocks[i] = reedSolomon(block, ecLen);
        }

        // 交织：先各块数据码字逐列，再各块纠错码字逐列
        List<Byte> out = new ArrayList<Byte>();
        int maxDataLen = shortLen + (numLongBlocks > 0 ? 1 : 0);
        for (int col = 0; col < maxDataLen; col++) {
            for (int i = 0; i < numBlocks; i++) {
                if (col < dataBlocks[i].length) {
                    out.add(dataBlocks[i][col]);
                }
            }
        }
        for (int col = 0; col < ecLen; col++) {
            for (int i = 0; i < numBlocks; i++) {
                out.add(ecBlocks[i][col]);
            }
        }

        byte[] result = new byte[out.size()];
        for (int i = 0; i < out.size(); i++) {
            result[i] = out.get(i);
        }
        return result;
    }

    // ------------------------------------------------------------ Reed-Solomon

    private static byte[] reedSolomon(byte[] data, int ecLen) {
        // 生成多项式
        int[] gen = new int[ecLen];
        gen[ecLen - 1] = 1;
        int root = 1;
        for (int i = 0; i < ecLen; i++) {
            for (int j = 0; j < ecLen; j++) {
                gen[j] = gfMul(gen[j], root);
                if (j + 1 < ecLen) {
                    gen[j] ^= gen[j + 1];
                }
            }
            root = gfMul(root, 0x02);
        }

        // 求余
        int[] rem = new int[ecLen];
        for (int i = 0; i < data.length; i++) {
            int factor = (data[i] & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int j = 0; j < ecLen; j++) {
                rem[j] ^= gfMul(gen[j], factor);
            }
        }

        byte[] ec = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) {
            ec[i] = (byte) rem[i];
        }
        return ec;
    }

    private static int gfMul(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z & 0xFF;
    }

    // ------------------------------------------------------------ 图案绘制

    private void setFunction(int x, int y, boolean dark) {
        if (x < 0 || y < 0 || x >= size || y >= size) {
            return;
        }
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private void drawFunctionPatterns() {
        // 时钟图案
        for (int i = 0; i < size; i++) {
            setFunction(6, i, i % 2 == 0);
            setFunction(i, 6, i % 2 == 0);
        }

        // 三个定位图案（含分隔符）
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);

        // 校正图案
        int[] pos = ALIGNMENT[version];
        for (int i = 0; i < pos.length; i++) {
            for (int j = 0; j < pos.length; j++) {
                boolean corner = (i == 0 && j == 0)
                        || (i == 0 && j == pos.length - 1)
                        || (i == pos.length - 1 && j == 0);
                if (!corner) {
                    drawAlignment(pos[i], pos[j]);
                }
            }
        }

        // 格式信息占位（真实值在掩码后写入）
        drawFormatBits(0);

        // 版本信息（版本 7 起）
        if (version >= 7) {
            drawVersionBits();
        }
    }

    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && y >= 0 && x < size && y < size) {
                    setFunction(x, y, dist != 2 && dist != 4);
                }
            }
        }
    }

    private void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunction(cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private void drawFormatBits(int mask) {
        int data = (EC_FORMAT_BITS << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        // 左上
        for (int i = 0; i <= 5; i++) {
            setFunction(8, i, getBit(bits, i));
        }
        setFunction(8, 7, getBit(bits, 6));
        setFunction(8, 8, getBit(bits, 7));
        setFunction(7, 8, getBit(bits, 8));
        for (int i = 9; i < 15; i++) {
            setFunction(14 - i, 8, getBit(bits, i));
        }

        // 右上 + 左下
        for (int i = 0; i < 8; i++) {
            setFunction(size - 1 - i, 8, getBit(bits, i));
        }
        for (int i = 8; i < 15; i++) {
            setFunction(8, size - 15 + i, getBit(bits, i));
        }
        setFunction(8, size - 8, true); // 固定深色模块
    }

    private void drawVersionBits() {
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = (version << 12) | rem;

        for (int i = 0; i < 18; i++) {
            boolean bit = getBit(bits, i);
            int a = size - 11 + i % 3;
            int b = i / 3;
            setFunction(a, b, bit);
            setFunction(b, a, bit);
        }
    }

    private void drawCodewords(byte[] data) {
        int i = 0;
        int totalBits = data.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5; // 跳过时钟列
            }
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!isFunction[y][x] && i < totalBits) {
                        modules[y][x] = getBit(data[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private static boolean getBit(int value, int index) {
        return ((value >>> index) & 1) != 0;
    }

    // ------------------------------------------------------------ 掩码

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunction[y][x]) {
                    continue;
                }
                boolean invert;
                switch (mask) {
                    case 0:
                        invert = (x + y) % 2 == 0;
                        break;
                    case 1:
                        invert = y % 2 == 0;
                        break;
                    case 2:
                        invert = x % 3 == 0;
                        break;
                    case 3:
                        invert = (x + y) % 3 == 0;
                        break;
                    case 4:
                        invert = (x / 3 + y / 2) % 2 == 0;
                        break;
                    case 5:
                        invert = x * y % 2 + x * y % 3 == 0;
                        break;
                    case 6:
                        invert = (x * y % 2 + x * y % 3) % 2 == 0;
                        break;
                    case 7:
                        invert = ((x + y) % 2 + x * y % 3) % 2 == 0;
                        break;
                    default:
                        invert = false;
                        break;
                }
                if (invert) {
                    modules[y][x] = !modules[y][x];
                }
            }
        }
    }

    private void applyBestMask() {
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] backup = copy(modules);

        for (int mask = 0; mask < 8; mask++) {
            applyMask(mask);
            drawFormatBits(mask);
            int penalty = penaltyScore();
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
            }
            modules = copy(backup);
            // drawFormatBits 会改写功能区，restore 时一并还原
            for (int y = 0; y < size; y++) {
                System.arraycopy(backup[y], 0, modules[y], 0, size);
            }
        }

        applyMask(bestMask);
        drawFormatBits(bestMask);
    }

    private static boolean[][] copy(boolean[][] src) {
        boolean[][] out = new boolean[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = new boolean[src[i].length];
            System.arraycopy(src[i], 0, out[i], 0, src[i].length);
        }
        return out;
    }

    private int penaltyScore() {
        int penalty = 0;

        // 规则 1：行/列连续同色
        for (int y = 0; y < size; y++) {
            boolean color = modules[y][0];
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (modules[y][x] == color) {
                    run++;
                    if (run == 5) {
                        penalty += 3;
                    } else if (run > 5) {
                        penalty += 1;
                    }
                } else {
                    color = modules[y][x];
                    run = 1;
                }
            }
        }
        for (int x = 0; x < size; x++) {
            boolean color = modules[0][x];
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (modules[y][x] == color) {
                    run++;
                    if (run == 5) {
                        penalty += 3;
                    } else if (run > 5) {
                        penalty += 1;
                    }
                } else {
                    color = modules[y][x];
                    run = 1;
                }
            }
        }

        // 规则 2：2x2 同色块
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) {
                    penalty += 3;
                }
            }
        }

        // 规则 4：深色比例偏离 50%
        int dark = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (modules[y][x]) {
                    dark++;
                }
            }
        }
        int total = size * size;
        int k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1;
        penalty += Math.max(0, k) * 10;

        return penalty;
    }

    // ------------------------------------------------------------ 输出

    private boolean[][] withMargin(int margin) {
        int outSize = size + margin * 2;
        boolean[][] out = new boolean[outSize][outSize];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                out[y + margin][x + margin] = modules[y][x];
            }
        }
        return out;
    }

    // ------------------------------------------------------------ 位缓冲

    private static final class BitBuffer {
        private final List<Boolean> bits = new ArrayList<Boolean>();

        void append(int value, int len) {
            for (int i = len - 1; i >= 0; i--) {
                bits.add(((value >>> i) & 1) != 0);
            }
        }

        int size() {
            return bits.size();
        }

        byte[] toBytes() {
            int byteCount = (bits.size() + 7) / 8;
            byte[] out = new byte[byteCount];
            for (int i = 0; i < bits.size(); i++) {
                if (bits.get(i)) {
                    out[i >>> 3] |= (byte) (1 << (7 - (i & 7)));
                }
            }
            return out;
        }
    }
}
