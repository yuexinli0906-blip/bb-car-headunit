package com.hangsheng.bilimusic;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 播放服务 —— 播放逻辑的唯一宿主。
 *
 * 相对网易云那版的关键差异：
 *  网易云的音频地址是标准 mp3/aac，可以直接喂给 MediaPlayer；
 *  B 站的音频是 fMP4，Android 4.4 播不了，所以这里多了一条
 *  「下载 → 转 ADTS → 播本地文件」的链路。
 *
 * 为什么不边下边播：
 *  ADTS 是裸帧流，MediaPlayer 需要可寻址的本地文件才能正确报告进度和响应拖动。
 *  流式播放会让进度条和时长全错。
 */
public class MusicService extends Service {

    private static final String TAG = "BiliMusicSvc";

    private static final String PREF = "bili_car";
    private static final String K_QUALITY = "quality";

    /** 缓存目录上限：车机存储紧张，超过就清最旧的文件。 */
    private static final long CACHE_LIMIT = 200L * 1024 * 1024;

    private static MusicService instance;

    private final IBinder localBinder = new LocalBinder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Track> queue = new ArrayList<Track>();

    private MediaPlayer mp;
    private AudioManager am;
    private AudioManager.OnAudioFocusChangeListener focusListener;

    private int index = -1;
    private int quality = BiliApi.Q_192;
    private boolean playing = false;
    /** 正在准备（下载/转换）中的曲目，避免重复触发。 */
    private Track preparing;
    private boolean userSeeking;
    private int playGeneration;

    private Listener listener;

    /** 界面回调。 */
    public interface Listener {
        void onSongChanged(Track t);

        void onProgress(int pos, int dur);

        void onStateChanged(boolean playing);

        void onMessage(String msg);

        /** 缓存进度：0..100；负数表示不再显示。 */
        void onCache(int percent);
    }

    public class LocalBinder extends Binder {
        public MusicService getService() {
            return MusicService.this;
        }
    }

    public static MusicService get() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        quality = getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getInt(K_QUALITY, BiliApi.Q_192);

        focusListener = new AudioManager.OnAudioFocusChangeListener() {
            @Override
            public void onAudioFocusChange(int change) {
                handleFocusChange(change);
            }
        };
        startForegroundCompat();
        Log.i(TAG, "service created, hsae=" + HsaeSource.isAvailable());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return localBinder;
    }

    @Override
    public void onDestroy() {
        instance = null;
        abandonFocus();
        stopPlayer();
        HsaeSource.release(getPackageName());
        super.onDestroy();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    // ------------------------------------------------------------ 队列

    public List<Track> getQueue() {
        return queue;
    }

    public int getIndex() {
        return index;
    }

    public Track current() {
        if (index >= 0 && index < queue.size()) {
            return queue.get(index);
        }
        return null;
    }

    public boolean isPlaying() {
        return playing;
    }

    public int getQuality() {
        return quality;
    }

    public void setQuality(int q) {
        quality = q;
        getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putInt(K_QUALITY, q).commit();
    }

    /** 用新列表替换队列并从指定位置播放。 */
    public void setQueue(List<Track> list, int start) {
        stopPlayer();
        queue.clear();
        queue.addAll(list);
        index = -1;
        if (start >= 0 && start < queue.size()) {
            playAt(start);
        } else {
            notifySong(null);
        }
    }

    /** 追加到队列末尾。 */
    public void append(List<Track> list) {
        queue.addAll(list);
    }

    // ------------------------------------------------------------ 播放控制

    public void playAt(int i) {
        if (i < 0 || i >= queue.size()) {
            return;
        }
        index = i;
        Track t = queue.get(i);
        prepareAndPlay(t, 0);
    }

    public void toggle() {
        if (playing) {
            pause();
        } else if (mp != null && index >= 0) {
            resume();
        } else if (!queue.isEmpty()) {
            playAt(index < 0 ? 0 : index);
        }
    }

    public void next() {
        if (queue.isEmpty()) {
            return;
        }
        int i = index + 1;
        if (i >= queue.size()) {
            i = 0;
        }
        playAt(i);
    }

    public void prev() {
        if (queue.isEmpty()) {
            return;
        }
        // 播过 3 秒就回到开头，符合车机上的操作直觉
        if (mp != null && playing && mp.getCurrentPosition() > 3000) {
            seekTo(0);
            return;
        }
        int i = index - 1;
        if (i < 0) {
            i = queue.size() - 1;
        }
        playAt(i);
    }

    public void seekTo(int ms) {
        if (mp != null) {
            try {
                mp.seekTo(ms);
            } catch (Throwable ignored) {
            }
        }
    }

    public void setUserSeeking(boolean b) {
        userSeeking = b;
    }

    public void pollProgress() {
        if (mp == null || !playing) {
            return;
        }
        try {
            int pos = mp.getCurrentPosition();
            int dur = mp.getDuration();
            if (listener != null) {
                listener.onProgress(pos, dur);
            }
        } catch (Throwable ignored) {
        }
    }

    private void pause() {
        if (mp != null && playing) {
            try {
                mp.pause();
            } catch (Throwable ignored) {
            }
            playing = false;
            notifyState();
        }
    }

    private void resume() {
        if (mp == null) {
            return;
        }
        if (!HsaeSource.acquire(getPackageName())) {
            Log.w(TAG, "音源申请失败，可能无声");
        }
        requestFocus();
        try {
            mp.start();
            playing = true;
            notifyState();
        } catch (Throwable t) {
            Log.w(TAG, "resume failed", t);
        }
    }

    // ------------------------------------------------------------ 准备与播放

    /**
     * 下载、转换并播放。
     *
     * @param startAt 从第几毫秒开始播（失败重试时保留进度）
     */
    private void prepareAndPlay(final Track t, final int startAt) {
        final int gen = ++playGeneration;
        stopPlayer();
        preparing = t;
        notifySong(t);
        notifyCache(-1);

        if (t.invalid) {
            notifyMessage("该视频已失效或被设为私密");
            preparing = null;
            return;
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                File cached = null;
                try {
                    File dir = cacheDir();
                    File raw = new File(dir, t.key().replace('#', '_') + ".m4s");
                    File aac = new File(dir, t.key().replace('#', '_') + ".aac");

                    if (!aac.exists() || aac.length() < 1024) {
                        // 取地址
                        final BiliApi.Stream[] holder = new BiliApi.Stream[1];
                        String err = null;
                        int tryQ = quality;
                        // 依次尝试请求档位 → 降一档 → 再降一档
                        while (holder[0] == null) {
                            try {
                                holder[0] = BiliApi.audioStream(t.bvid, t.cid, tryQ);
                            } catch (Exception e) {
                                err = e.getMessage();
                                int lower = lowerQuality(tryQ);
                                if (lower == tryQ) {
                                    break;
                                }
                                tryQ = lower;
                                notifyMessage("该音质不可用，降档重试");
                            }
                        }
                        if (holder[0] == null) {
                            fail(gen, "取音频地址失败：" + (err == null ? "未知错误" : err));
                            return;
                        }
                        final BiliApi.Stream st = holder[0];
                        t.quality = st.quality;

                        // 下载
                        boolean ok = false;
                        String dlErr = null;
                        for (int attempt = 0; attempt < 2 && !ok; attempt++) {
                            String url = attempt == 0 ? st.url : st.backup;
                            if (url == null || url.length() == 0) {
                                continue;
                            }
                            try {
                                // 临时文件名带 key：快速切歌时旧下载和新下载不会互相覆盖
                                File tmp = new File(dir, t.key().replace('#', '_') + ".part");
                                if (tmp.exists()) {
                                    tmp.delete();
                                }
                                BiliHttp.download(url, tmp, new BiliHttp.ProgressListener() {
                                    @Override
                                    public void onProgress(long done, long total) {
                                        if (gen != playGeneration) {
                                            return;
                                        }
                                        int pct = total > 0 ? (int) (done * 100 / total) : 0;
                                        notifyCache(pct);
                                    }
                                });
                                if (tmp.length() < 1024) {
                                    throw new Exception("下载内容过短");
                                }
                                tmp.renameTo(raw);
                                ok = true;
                            } catch (Exception e) {
                                dlErr = e.getMessage();
                            }
                        }
                        if (!ok) {
                            fail(gen, "下载失败：" + (dlErr == null ? "未知错误" : dlErr));
                            return;
                        }

                        // 转换
                        notifyMessage("正在转换音频…");
                        M4sToAac.Info info = M4sToAac.convert(raw, aac, null);
                        Log.i(TAG, "convert ok: frames=" + info.frames
                                + " rate=" + info.sampleRate + " dur=" + info.durationMs);
                        // 原始文件不再需要
                        if (raw.exists()) {
                            raw.delete();
                        }
                    }

                    if (gen != playGeneration) {
                        // 期间用户已切歌，丢弃结果
                        return;
                    }
                    cached = aac;
                    trimCache(dir);

                    final File target = cached;
                    final int pos = startAt;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != playGeneration) {
                                return;
                            }
                            startPlayer(target, pos, gen);
                        }
                    });
                } catch (Throwable e) {
                    Log.w(TAG, "prepare failed", e);
                    fail(gen, "播放失败：" + e.getMessage());
                } finally {
                    if (gen == playGeneration) {
                        preparing = null;
                    }
                }
            }
        }).start();
    }

    private void fail(final int gen, final String msg) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (gen != playGeneration) {
                    return;
                }
                notifyCache(-1);
                notifyMessage(msg);
                playing = false;
                notifyState();
            }
        });
    }

    private void startPlayer(File file, int startAt, final int gen) {
        final int startPos = startAt;
        stopPlayer();
        try {
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(file.getAbsolutePath());
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    if (gen != playGeneration) {
                        return;
                    }
                    next();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    Log.w(TAG, "MediaPlayer error what=" + what + " extra=" + extra);
                    if (gen == playGeneration) {
                        notifyMessage("解码失败，文件可能损坏");
                        playing = false;
                        notifyState();
                    }
                    return true;
                }
            });
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    if (gen != playGeneration) {
                        return;
                    }
                    notifyCache(-1);
                    if (startPos > 0) {
                        try {
                            mp.seekTo(startPos);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!HsaeSource.acquire(getPackageName())) {
                        Log.w(TAG, "音源申请失败，可能无声");
                    }
                    requestFocus();
                    mp.start();
                    playing = true;
                    notifyState();
                }
            });
            mp.prepareAsync();
        } catch (Throwable t) {
            Log.w(TAG, "startPlayer failed", t);
            notifyMessage("播放器初始化失败");
        }
    }

    private void stopPlayer() {
        if (mp != null) {
            try {
                mp.setOnCompletionListener(null);
                mp.setOnErrorListener(null);
                mp.setOnPreparedListener(null);
                mp.stop();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
            mp = null;
        }
        playing = false;
    }

    // ------------------------------------------------------------ 缓存

    private File cacheDir() {
        // 外置存储不可用时退回内部缓存目录，否则 new File(null, ...) 会抛 NPE
        File base = getExternalFilesDir(null);
        if (base == null) {
            base = getCacheDir();
        }
        File dir = new File(base, "audio");
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            Log.w(TAG, "创建缓存目录失败: " + dir);
        }
        return dir;
    }

    /** 缓存超限时删掉最旧的文件。 */
    private void trimCache(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long total = 0;
            for (int i = 0; i < files.length; i++) {
                total += files[i].length();
            }
            if (total <= CACHE_LIMIT) {
                return;
            }
            // 按修改时间从旧到新排
            for (int i = 0; i < files.length - 1; i++) {
                for (int j = i + 1; j < files.length; j++) {
                    if (files[j].lastModified() < files[i].lastModified()) {
                        File tmp = files[i];
                        files[i] = files[j];
                        files[j] = tmp;
                    }
                }
            }
            for (int i = 0; i < files.length && total > CACHE_LIMIT * 3 / 4; i++) {
                String name = files[i].getName();
                // 正在播放的文件不能删
                Track cur = current();
                if (cur != null && name.startsWith(cur.key().replace('#', '_'))) {
                    continue;
                }
                total -= files[i].length();
                files[i].delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "trimCache failed", t);
        }
    }

    /** 缓存占用（字节），给界面显示。 */
    public long cacheSize() {
        try {
            File[] files = cacheDir().listFiles();
            long total = 0;
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    total += files[i].length();
                }
            }
            return total;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 清空缓存。 */
    public void clearCache() {
        try {
            File[] files = cacheDir().listFiles();
            if (files == null) {
                return;
            }
            Track cur = current();
            String keep = cur == null ? null : cur.key().replace('#', '_');
            for (int i = 0; i < files.length; i++) {
                if (keep != null && files[i].getName().startsWith(keep)) {
                    continue;
                }
                files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private int lowerQuality(int q) {
        if (q >= BiliApi.Q_192) {
            return BiliApi.Q_132;
        }
        if (q >= BiliApi.Q_132) {
            return BiliApi.Q_64;
        }
        return q;
    }

    // ------------------------------------------------------------ 音源焦点

    private void requestFocus() {
        try {
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        } catch (Throwable ignored) {
        }
    }

    private void abandonFocus() {
        try {
            am.abandonAudioFocus(focusListener);
        } catch (Throwable ignored) {
        }
    }

    private void handleFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            pause();
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (mp != null && !playing) {
                resume();
            }
        }
    }

    // ------------------------------------------------------------ 通知

    private void startForegroundCompat() {
        try {
            Notification n = new Notification();
            n.icon = android.R.drawable.ic_media_play;
            n.flags = Notification.FLAG_ONGOING_EVENT;
            n.when = System.currentTimeMillis();
            startForeground(1, n);
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
        }
    }

    private void notifySong(final Track t) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onSongChanged(t);
                }
            }
        });
    }

    private void notifyState() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onStateChanged(playing);
                }
            }
        });
    }

    private void notifyMessage(final String msg) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onMessage(msg);
                }
            }
        });
    }

    private void notifyCache(final int pct) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onCache(pct);
                }
            }
        });
    }
}
