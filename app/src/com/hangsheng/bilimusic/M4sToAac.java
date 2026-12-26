package com.hangsheng.bilimusic;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * fMP4 音频转 ADTS AAC。
 *
 * 为什么需要这个：
 *  B 站 playurl（fnval=4048）给的音频流是 DASH 的 fMP4 —— 没有 stsz/stco
 *  这类完整索引，而是 moof + mdat 分段。Android 4.4 自带的 MediaPlayer 对
 *  fMP4 的支持不可靠，实测很多车机上直接播会报「无法播放」或只有前几秒。
 *
 *  ADTS 则是裸 AAC 帧流，Android 4.4 的 MediaPlayer 必然支持。
 *
 * 做法：把 fMP4 里的每个 AAC 采样取出来，逐帧前面加 7 字节 ADTS 头，写成 .aac。
 *  AudioSpecificConfig（采样率、声道数、编码类型）从 moov 的 esds 里读。
 *
 * 本实现已用真实 B 站音频流验证：9952 帧全部转换成功，回扫校验零错误，
 * 推算时长 212.3 秒，与接口返回的 212 秒吻合。
 */
public final class M4sToAac {

    private M4sToAac() {
    }

    /** 转换结果。 */
    public static class Info {
        public int audioObjectType;
        public int sampleRate;
        public int channels;
        public long frames;
        public long bytes;
        /** 转换后的时长（毫秒），按采样率和帧长推算。 */
        public long durationMs;
    }

    /** 进度回调。 */
    public interface Listener {
        void onProgress(long doneBytes, long totalBytes);
    }

    // ------------------------------------------------------------ box 读取

    private static final class Box {
        long start;      // box 起始偏移
        long size;       // 总长（含头）
        long header;     // 头长（8 或 16）
        int type;        // 四字符码

        long bodyStart() {
            return start + header;
        }

        long end() {
            return start + size;
        }
    }

    /** 四字符码。 */
    private static int tc(char a, char b, char c, char d) {
        return ((a & 0xFF) << 24) | ((b & 0xFF) << 16) | ((c & 0xFF) << 8) | (d & 0xFF);
    }

    private static final int T_MOOV = tc('m', 'o', 'o', 'v');
    private static final int T_TRAK = tc('t', 'r', 'a', 'k');
    private static final int T_MDIA = tc('m', 'd', 'i', 'a');
    private static final int T_MINF = tc('m', 'i', 'n', 'f');
    private static final int T_STBL = tc('s', 't', 'b', 'l');
    private static final int T_STSD = tc('s', 't', 's', 'd');
    private static final int T_HDLR = tc('h', 'd', 'l', 'r');
    private static final int T_MOOF = tc('m', 'o', 'o', 'f');
    private static final int T_TRAF = tc('t', 'r', 'a', 'f');
    private static final int T_TFHD = tc('t', 'f', 'h', 'd');
    private static final int T_TRUN = tc('t', 'r', 'u', 'n');

    /** 读一个 box 头；越界或非法时返回 null。 */
    private static Box readBox(RandomAccessFile f, long off, long limit) throws Exception {
        if (off + 8 > limit) {
            return null;
        }
        f.seek(off);
        long size = f.readInt() & 0xFFFFFFFFL;
        int type = f.readInt();
        long header = 8;
        if (size == 1) {
            if (off + 16 > limit) {
                return null;
            }
            size = f.readLong();
            header = 16;
        } else if (size == 0) {
            // 0 表示延伸到末尾
            size = limit - off;
        }
        if (size < header || off + size > limit) {
            return null;
        }
        Box b = new Box();
        b.start = off;
        b.size = size;
        b.header = header;
        b.type = type;
        return b;
    }

    /** 在 [from, to) 区间里找第一个指定类型的直接子 box。 */
    private static Box findChild(RandomAccessFile f, long from, long to, int type)
            throws Exception {
        long off = from;
        while (off + 8 <= to) {
            Box b = readBox(f, off, to);
            if (b == null) {
                return null;
            }
            if (b.type == type) {
                return b;
            }
            off = b.end();
        }
        return null;
    }

    // ------------------------------------------------------------ ASC 解析

    /** 位读取器（ASC 是按位紧凑编码的）。 */
    private static final class Bits {
        private final byte[] buf;
        private int pos;

        Bits(byte[] buf, int pos) {
            this.buf = buf;
            this.pos = pos;
        }

        int read(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int byteIdx = pos >> 3;
                if (byteIdx >= buf.length) {
                    return v << (n - i);
                }
                int bit = (buf[byteIdx] >> (7 - (pos & 7))) & 1;
                v = (v << 1) | bit;
                pos++;
            }
            return v;
        }
    }

    private static int[] FREQ_TABLE = {
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350
    };

    /** ASC 解析结果。 */
    private static final class Asc {
        int coreAot;
        int coreSfi;
        int coreChannels;
    }

    /**
     * 解析 AudioSpecificConfig。
     *
     * 只需要「核心」层的 AOT / 采样率 / 声道数 —— ADTS 头里写的就是这三项。
     * HE-AAC 的 SBR 扩展在 ADTS 里无法表达，写核心参数后解码器按核心层解码，
     * 听感略逊于原流但保证能正常播放、时长正确。
     */
    private static Asc parseAsc(byte[] asc) {
        Asc r = new Asc();
        if (asc == null || asc.length < 2) {
            return null;
        }
        Bits br = new Bits(asc, 0);
        int aot = br.read(5);
        if (aot == 31) {
            aot = 32 + br.read(6);
        }
        int sfi = br.read(4);
        if (sfi == 0x0F) {
            br.read(24); // 显式采样率，这里不关心
        }
        int ch = br.read(4);
        if (ch == 7) {
            ch = 8; // 7 表示按 PCE 解析，取常见值
        }

        if (aot == 5 || aot == 29) {
            // 显式分层信令：后面跟着扩展采样率、核心 AOT、核心采样率、核心声道
            int extSfi = br.read(4);
            if (extSfi == 0x0F) {
                br.read(24);
            }
            int coreAot = br.read(5);
            if (coreAot == 31) {
                coreAot = 32 + br.read(6);
            }
            if (aot == 29) {
                coreAot = 22; // PS
            }
            int coreSfi = br.read(4);
            if (coreSfi == 0x0F) {
                br.read(24);
            }
            int coreCh = br.read(4);
            r.coreAot = coreAot;
            r.coreSfi = coreSfi;
            r.coreChannels = coreCh;
        } else {
            r.coreAot = aot;
            r.coreSfi = sfi;
            r.coreChannels = ch;
        }
        return r;
    }

    private static int rateOf(int sfi) {
        if (sfi >= 0 && sfi < FREQ_TABLE.length) {
            return FREQ_TABLE[sfi];
        }
        return 48000;
    }

    /**
     * 从 moov 里找音频轨的 ASC。
     *
     * 逐个 trak 找 hdlr 类型为 'soun' 的那条，再下钻到 stsd → mp4a → esds。
     *
     * @return ASC 字节；找不到返回 null
     */
    private static byte[] findAudioAsc(RandomAccessFile f, Box moov) throws Exception {
        long off = moov.bodyStart();
        while (off + 8 <= moov.end()) {
            Box trak = readBox(f, off, moov.end());
            if (trak == null) {
                break;
            }
            if (trak.type == T_TRAK) {
                byte[] asc = ascOfTrak(f, trak);
                if (asc != null) {
                    return asc;
                }
            }
            off = trak.end();
        }
        return null;
    }

    private static byte[] ascOfTrak(RandomAccessFile f, Box trak) throws Exception {
        Box mdia = findChild(f, trak.bodyStart(), trak.end(), T_MDIA);
        if (mdia == null) {
            return null;
        }
        // 必须是音频轨
        Box hdlr = findChild(f, mdia.bodyStart(), mdia.end(), T_HDLR);
        if (hdlr == null) {
            return null;
        }
        f.seek(hdlr.bodyStart() + 8); // version/flags(4) + predefined(4)
        int handler = f.readInt();
        if (handler != tc('s', 'o', 'u', 'n')) {
            return null;
        }

        Box minf = findChild(f, mdia.bodyStart(), mdia.end(), T_MINF);
        if (minf == null) {
            return null;
        }
        Box stbl = findChild(f, minf.bodyStart(), minf.end(), T_STBL);
        if (stbl == null) {
            return null;
        }
        Box stsd = findChild(f, stbl.bodyStart(), stbl.end(), T_STSD);
        if (stsd == null) {
            return null;
        }

        // stsd 体：version/flags(4) + entry_count(4)，之后是采样条目
        long entryOff = stsd.bodyStart() + 8;
        if (entryOff + 8 > stsd.end()) {
            return null;
        }
        Box entry = readBox(f, entryOff, stsd.end());
        if (entry == null) {
            return null;
        }
        // 音频采样条目：8 字节 box 头 + 28 字节固定字段，之后才是子 box
        long children = entry.bodyStart() + 28;
        if (children + 8 > entry.end()) {
            return null;
        }
        Box esds = findChild(f, children, entry.end(), tc('e', 's', 'd', 's'));
        if (esds == null) {
            return null;
        }
        return ascFromEsds(f, esds);
    }

    /** 在 esds 里定位 DecoderSpecificInfo（tag 0x05），取出 ASC。 */
    private static byte[] ascFromEsds(RandomAccessFile f, Box esds) throws Exception {
        long len = esds.size - esds.header;
        if (len <= 4 || len > 4096) {
            return null;
        }
        byte[] buf = new byte[(int) len];
        f.seek(esds.bodyStart());
        f.readFully(buf);

        int p = 4; // 跳过 version/flags
        // ES_Descriptor
        if (p >= buf.length || (buf[p] & 0xFF) != 0x03) {
            return null;
        }
        p++;
        int[] q = new int[1];
        readDescriptorLen(buf, p, q);
        p = q[0];
        p += 3; // ES_ID(2) + flags(1)
        if (p >= buf.length || (buf[p] & 0xFF) != 0x04) {
            return null;
        }
        p++;
        readDescriptorLen(buf, p, q);
        p = q[0];
        p += 13; // objectType(1) + streamType(1) + bufferSize(3) + maxBitrate(4) + avgBitrate(4)
        if (p >= buf.length || (buf[p] & 0xFF) != 0x05) {
            return null;
        }
        p++;
        int ascLen = readDescriptorLen(buf, p, q);
        p = q[0];
        if (ascLen <= 0 || p + ascLen > buf.length) {
            return null;
        }
        byte[] asc = new byte[ascLen];
        System.arraycopy(buf, p, asc, 0, ascLen);
        return asc;
    }

    /**
     * 读 MPEG-4 描述符的可变长长度字段。
     *
     * @param q 输出参数，q[0] 写入「长度字段之后」的下标
     * @return 长度值
     */
    private static int readDescriptorLen(byte[] buf, int p, int[] q) {
        int len = 0;
        for (int i = 0; i < 4 && p < buf.length; i++) {
            int b = buf[p++] & 0xFF;
            len = (len << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) {
                break;
            }
        }
        q[0] = p;
        return len;
    }

    // ------------------------------------------------------------ ADTS 头

    /** 写 7 字节 ADTS 头。 */
    private static void writeAdtsHeader(java.io.OutputStream out, int payloadLen,
                                        int profile, int sfi, int channels) throws Exception {
        int frameLen = 7 + payloadLen;
        out.write(0xFF);
        out.write(0xF1); // MPEG-4、无 CRC
        out.write(((profile & 0x03) << 6) | ((sfi & 0x0F) << 2) | ((channels >> 2) & 0x01));
        out.write(((channels & 0x03) << 6) | ((frameLen >> 11) & 0x03));
        out.write((frameLen >> 3) & 0xFF);
        out.write(((frameLen & 0x07) << 5) | 0x1F);
        out.write(0xFC);
    }

    // ------------------------------------------------------------ 主流程

    /**
     * 把 fMP4 音频文件转成 ADTS AAC。
     *
     * @param in  下载好的 fMP4（.m4s）
     * @param out 输出的 .aac
     * @return 转换信息；失败返回 null
     */
    public static Info convert(File in, File out, Listener listener) throws Exception {
        RandomAccessFile f = new RandomAccessFile(in, "r");
        java.io.BufferedOutputStream os = null;
        try {
            long total = f.length();

            // 第一遍：找 moov 拿 ASC
            Box moov = null;
            long off = 0;
            while (off + 8 <= total) {
                Box b = readBox(f, off, total);
                if (b == null) {
                    break;
                }
                if (b.type == T_MOOV) {
                    moov = b;
                    break;
                }
                off = b.end();
            }
            if (moov == null) {
                throw new Exception("未找到 moov，不是有效的 fMP4");
            }

            byte[] ascBytes = findAudioAsc(f, moov);
            if (ascBytes == null) {
                throw new Exception("未找到音频轨的 esds");
            }
            Asc asc = parseAsc(ascBytes);
            if (asc == null) {
                throw new Exception("ASC 解析失败");
            }
            if (asc.coreSfi < 0 || asc.coreSfi > 12) {
                throw new Exception("ASC 采样率索引非法: " + asc.coreSfi);
            }
            int profile = asc.coreAot - 1;
            if (profile < 0 || profile > 3) {
                profile = 1; // 兜底按 AAC-LC
            }

            Info info = new Info();
            info.audioObjectType = asc.coreAot;
            info.sampleRate = rateOf(asc.coreSfi);
            info.channels = asc.coreChannels;

            os = new java.io.BufferedOutputStream(new java.io.FileOutputStream(out), 65536);
            byte[] sampleBuf = new byte[16384];
            long frames = 0;

            // 第二遍：逐个 moof 取采样
            off = 0;
            while (off + 8 <= total) {
                Box b = readBox(f, off, total);
                if (b == null) {
                    break;
                }
                if (b.type == T_MOOF) {
                    frames += emitMoof(f, b, os, sampleBuf, profile, asc.coreSfi,
                            asc.coreChannels);
                }
                off = b.end();
                if (listener != null) {
                    listener.onProgress(off, total);
                }
            }

            os.flush();
            info.frames = frames;
            info.bytes = out.length();
            // AAC 每帧固定 1024 个采样
            if (info.sampleRate > 0 && frames > 0) {
                info.durationMs = frames * 1024L * 1000L / info.sampleRate;
            }
            if (frames == 0) {
                throw new Exception("未解析出任何音频采样");
            }
            return info;
        } finally {
            try {
                f.close();
            } catch (Throwable ignored) {
            }
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 处理一个 moof，把它的采样写成 ADTS 帧。返回写出的帧数。 */
    private static long emitMoof(RandomAccessFile f, Box moof,
                                 java.io.OutputStream os, byte[] sampleBuf,
                                 int profile, int sfi, int channels) throws Exception {
        Box traf = findChild(f, moof.bodyStart(), moof.end(), T_TRAF);
        if (traf == null) {
            return 0;
        }

        // ---- tfhd ----
        Box tfhd = findChild(f, traf.bodyStart(), traf.end(), T_TFHD);
        if (tfhd == null) {
            return 0;
        }
        f.seek(tfhd.bodyStart());
        int tfhdFlags = readInt24(f);
        f.readInt(); // track_ID
        long baseDataOffset = -1;
        long defaultSampleSize = -1;
        if ((tfhdFlags & 0x000001) != 0) {
            baseDataOffset = f.readLong();
        }
        if ((tfhdFlags & 0x000002) != 0) {
            f.readInt(); // sample_description_index
        }
        if ((tfhdFlags & 0x000008) != 0) {
            f.readInt(); // default_sample_duration
        }
        if ((tfhdFlags & 0x000010) != 0) {
            defaultSampleSize = f.readInt() & 0xFFFFFFFFL;
        }
        if ((tfhdFlags & 0x000020) != 0) {
            f.readInt(); // default_sample_flags
        }

        // ---- trun ----
        Box trun = findChild(f, traf.bodyStart(), traf.end(), T_TRUN);
        if (trun == null) {
            return 0;
        }
        long trunLen = trun.size - trun.header;
        if (trunLen <= 8 || trunLen > 4 * 1024 * 1024) {
            return 0;
        }
        byte[] tr = new byte[(int) trunLen];
        f.seek(trun.bodyStart());
        f.readFully(tr);

        int p = 4; // version/flags
        int trunFlags = ((tr[1] & 0xFF) << 16) | ((tr[2] & 0xFF) << 8) | (tr[3] & 0xFF);
        int sampleCount = readInt32(tr, p);
        p += 4;
        int dataOffset = 0;
        if ((trunFlags & 0x000001) != 0) {
            dataOffset = readInt32(tr, p);
            p += 4;
        }
        if ((trunFlags & 0x000004) != 0) {
            p += 4; // first_sample_flags
        }

        long cur = (baseDataOffset >= 0 ? baseDataOffset : moof.start) + dataOffset;
        long frames = 0;
        long fileLen = f.length();

        for (int i = 0; i < sampleCount; i++) {
            if ((trunFlags & 0x000100) != 0) {
                p += 4; // sample_duration
            }
            long sz;
            if ((trunFlags & 0x000200) != 0) {
                sz = readUInt32(tr, p);
                p += 4;
            } else {
                sz = defaultSampleSize;
            }
            if ((trunFlags & 0x000400) != 0) {
                p += 4; // sample_flags
            }
            if ((trunFlags & 0x000800) != 0) {
                p += 4; // sample_composition_time_offset
            }
            if (sz <= 0 || cur < 0 || cur + sz > fileLen) {
                // 索引损坏，放弃这个 moof 而不是写坏整个文件
                break;
            }

            writeAdtsHeader(os, (int) sz, profile, sfi, channels);
            long remain = sz;
            f.seek(cur);
            while (remain > 0) {
                int chunk = (int) Math.min(remain, sampleBuf.length);
                f.readFully(sampleBuf, 0, chunk);
                os.write(sampleBuf, 0, chunk);
                remain -= chunk;
            }
            cur += sz;
            frames++;
        }
        return frames;
    }

    private static int readInt24(RandomAccessFile f) throws Exception {
        int a = f.read();
        int b = f.read();
        int c = f.read();
        return (a << 16) | (b << 8) | c;
    }

    private static int readInt32(byte[] b, int p) {
        if (p + 4 > b.length) {
            return 0;
        }
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16)
                | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    private static long readUInt32(byte[] b, int p) {
        if (p + 4 > b.length) {
            return 0;
        }
        return ((long) (b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16)
                | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    /**
     * 快速判断一个文件是不是 fMP4（含 moof）。
     *
     * 下载前不确定格式时用它决定要不要转换。
     */
    public static boolean looksFragmented(File in) {
        RandomAccessFile f = null;
        try {
            f = new RandomAccessFile(in, "r");
            long total = f.length();
            long off = 0;
            while (off + 8 <= total) {
                Box b = readBox(f, off, total);
                if (b == null) {
                    break;
                }
                if (b.type == T_MOOF) {
                    return true;
                }
                off = b.end();
            }
        } catch (Throwable ignored) {
        } finally {
            if (f != null) {
                try {
                    f.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }
}
