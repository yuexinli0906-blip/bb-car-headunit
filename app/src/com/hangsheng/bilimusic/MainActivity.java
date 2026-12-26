package com.hangsheng.bilimusic;

import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 哔哩哔哩车机版主界面。
 *
 * 界面设计约定（2021 款 ix35，10.4 英寸竖屏，Android 4.4）：
 *
 *  1. 尺寸一律用「物理毫米」换算像素，不依赖车机上报的 dpi —— 原厂固件常把
 *     densityDpi 固定报成 160，用 dp 会导致字小到看不清。
 *  2. 触控目标不小于 14mm：行车中手指会晃，比手机端 44px 的标准更宽松。
 *  3. 每屏只有一个视觉焦点 —— 正在播放的卡片与粉色播放键；其余全部压在中性灰里。
 *  4. 颜色只用「中性灰 + B 站粉」，金色只留给大会员标记。
 *  5. 字号分四档，档与档之间有明显落差，不做渐变式微调。
 *  6. 所有可点元素都有按下态，按下只叠一层半透明色，不做位移，不让界面跳动。
 *
 * 相对网易云那版去掉的功能：歌词（B 站视频没有歌词接口）。
 */
public class MainActivity extends Activity {

    private static final String TAG = "BiliMusicCar";

    private static final String PREF = "bili_car";
    private static final String K_COOKIE = "cookie";

    /** 已知中控屏物理对角线：10.4 英寸。用于把毫米换算成像素。 */
    private static final float SCREEN_INCH = 10.4f;

    // ---- 字号四档（物理毫米）----
    private static final float DISPLAY_MM = 6.4f;   // 正在播放标题
    private static final float HEAD_MM = 5.2f;      // 分区标题
    private static final float BODY_MM = 4.6f;      // 列表标题
    private static final float SUB_MM = 4.0f;       // 副标题 / 按钮文字
    private static final float CAPTION_MM = 3.6f;   // 辅助信息

    // ---- 尺寸（物理毫米）----
    private static final float TOUCH_MM = 14f;      // 最小触控目标
    private static final float ROW_MM = 18f;        // 列表行高
    private static final float RADIUS_MM = 4f;      // 卡片圆角
    private static final float QR_MM = 58f;         // 二维码边长
    private static final float COVER_ROW_MM = 14f;  // 列表封面
    private static final float COVER_NOW_MM = 32f;  // 播放卡片封面

    // ---- 间距阶梯（物理毫米）----
    private static final float S1 = 1.5f;
    private static final float S2 = 3f;
    private static final float S3 = 4.5f;
    private static final float S4 = 6f;
    private static final float S5 = 9f;

    // ---- 色板：中性灰为主，粉色只给主操作 ----
    private static final int BG = 0xFF0E0F13;
    private static final int SURFACE = 0xFF181A20;
    private static final int SURFACE_2 = 0xFF20232B;
    private static final int SURFACE_3 = 0xFF2A2E38;
    private static final int LINE = 0xFF2E323C;
    private static final int BRAND = 0xFFFB7299;       // B 站粉
    private static final int BRAND_DIM = 0xFFD45B7C;
    private static final int TEXT = 0xFFF2F3F5;
    private static final int TEXT_2 = 0xFFA9AEB9;
    private static final int TEXT_3 = 0xFF808794;
    private static final int GOLD = 0xFFE3B341;
    private static final int WHITE = 0xFFFFFFFF;

    private SharedPreferences prefs;

    // ---- 屏幕度量 ----
    private int screenW;
    private int screenH;
    private boolean portrait;
    private float pxPerMm = 8.5f;

    // ---- 视图 ----
    private LinearLayout rootView;
    private View loginView;
    private View mainView;

    private RoundedImageView ivQr;
    private TextView tvQrHint;
    private TextView tvLoginStatus;
    private ProgressBar loginProgress;

    private RoundedImageView ivAvatar;
    private TextView tvAvatarInitial;
    private TextView tvAccount;
    private TextView tvVip;
    private TextView btnQuality;

    private LinearLayout favChipRow;
    private TextView tvListTitle;
    private TextView tvListCount;
    private ListView listView;
    private TrackAdapter adapter;

    private RoundedImageView ivNowCover;
    private TextView tvNowTitle;
    private TextView tvNowSub;
    private TextView tvNowQuality;
    private TextView tvPos;
    private TextView tvDur;
    private SeekBar seekBar;
    private IconButton btnPlay;
    private ProgressBar cacheBar;
    private TextView tvCache;

    private TextView tvStatus;
    private TextView tvScreen;
    private ProgressBar progress;

    // ---- 数据 ----
    private final List<Track> tracks = new ArrayList<Track>();
    private final List<BiliApi.FavFolder> folders = new ArrayList<BiliApi.FavFolder>();
    private BiliApi.Account account;
    private long currentFavId;
    private int folderPage = 1;
    private boolean folderHasMore;

    private boolean qrPolling;
    private boolean userSeeking;
    private boolean loadingMore;

    private MusicService svc;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            svc = ((MusicService.LocalBinder) service).getService();
            svc.setListener(svcListener);
            // 绑定时把服务里已有的状态同步到界面（切后台再回来不丢）
            syncFromService();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            svc = null;
        }
    };

    private final MusicService.Listener svcListener = new MusicService.Listener() {
        @Override
        public void onSongChanged(Track t) {
            tvNowTitle.setText(t == null ? "未在播放" : t.title);
            tvNowSub.setText(t == null ? "点列表里的视频开始播放" : t.subTitle());
            tvNowQuality.setVisibility(View.GONE);
            CoverLoader.load(ivNowCover, t == null ? "" : t.cover, mm(COVER_NOW_MM));
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
        }

        @Override
        public void onProgress(int pos, int dur) {
            if (userSeeking) {
                return;
            }
            if (dur > 0) {
                seekBar.setProgress((int) ((long) pos * 1000L / dur));
                tvDur.setText(Track.fmtDuration(dur));
            }
            tvPos.setText(Track.fmtDuration(pos));
        }

        @Override
        public void onStateChanged(boolean playing) {
            btnPlay.setIcon(playing ? Icons.PAUSE : Icons.PLAY);
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
        }

        @Override
        public void onMessage(String msg) {
            setStatus(msg, false);
        }

        @Override
        public void onCache(int percent) {
            if (percent < 0) {
                cacheBar.setVisibility(View.GONE);
                tvCache.setVisibility(View.GONE);
            } else {
                cacheBar.setVisibility(View.VISIBLE);
                tvCache.setVisibility(View.VISIBLE);
                cacheBar.setProgress(percent);
                tvCache.setText("缓冲 " + percent + "%");
            }
        }
    };

    /** 定时取播放进度，驱动进度条与时间。 */
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (svc != null) {
                svc.pollProgress();
            }
            ui.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        prefs = getSharedPreferences(PREF, Context.MODE_PRIVATE);
        BiliHttp.setCookie(prefs.getString(K_COOKIE, ""));

        initMetrics();

        rootView = new LinearLayout(this);
        rootView.setOrientation(LinearLayout.VERTICAL);
        rootView.setBackgroundColor(BG);
        setContentView(rootView);

        loginView = buildLoginView();
        mainView = buildMainView();

        ui.post(ticker);

        Intent si = new Intent(this, MusicService.class);
        startService(si);
        bindService(si, conn, Context.BIND_AUTO_CREATE);

        checkSession();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (svc != null) {
            svc.setListener(svcListener);
            syncFromService();
        }
    }

    @Override
    protected void onDestroy() {
        stopQrPolling();
        try {
            unbindService(conn);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    /** 把服务里的播放状态同步到界面。 */
    private void syncFromService() {
        if (svc == null) {
            return;
        }
        btnPlay.setIcon(svc.isPlaying() ? Icons.PAUSE : Icons.PLAY);
        Track cur = svc.current();
        if (cur != null) {
            svcListener.onSongChanged(cur);
        }
    }

    // ---------------------------------------------------------------- 屏幕度量

    private void initMetrics() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        portrait = screenH >= screenW;
        float diagPx = (float) Math.sqrt((double) screenW * screenW + (double) screenH * screenH);
        if (diagPx <= 0) {
            pxPerMm = 8.5f;
        } else {
            pxPerMm = diagPx / (SCREEN_INCH * 25.4f);
        }
        Log.i(TAG, "screen " + screenW + "x" + screenH + " pxPerMm=" + pxPerMm
                + " dpi=" + dm.densityDpi + " portrait=" + portrait);
    }

    private int mm(float v) {
        return Math.max(1, Math.round(v * pxPerMm));
    }

    private float mmFont(float v) {
        return v * pxPerMm;
    }

    // ---------------------------------------------------------------- 基础构件

    private TextView tv(String s, float sizeMm, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, mmFont(sizeMm));
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return t;
    }

    private TextView tvLine(String s, float sizeMm, int color, boolean bold) {
        TextView t = tv(s, sizeMm, color, bold);
        t.setMaxLines(1);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private GradientDrawable rrect(int color, float radiusMm) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(mm(radiusMm));
        return d;
    }

    private StateListDrawable pressable(int normal, int pressed, float radiusMm) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed}, rrect(pressed, radiusMm));
        d.addState(new int[0], rrect(normal, radiusMm));
        return d;
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout.LayoutParams lpWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams lpMatch() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private TextView pill(String text, int bg, int pressedBg, int fg, float heightMm) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, mmFont(SUB_MM));
        t.setTextColor(fg);
        t.setGravity(Gravity.CENTER);
        t.setBackground(pressable(bg, pressedBg, RADIUS_MM));
        t.setPadding(mm(S4), 0, mm(S4), 0);
        t.setMinHeight(mm(heightMm));
        t.setClickable(true);
        return t;
    }

    private LinearLayout card(float padMm) {
        LinearLayout c = vbox();
        c.setBackground(rrect(SURFACE, RADIUS_MM));
        c.setPadding(mm(padMm), mm(padMm), mm(padMm), mm(padMm));
        return c;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void setStatus(String s, boolean busy) {
        if (tvStatus != null) {
            tvStatus.setText(s);
        }
        if (progress != null) {
            progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
    }

    // ---------------------------------------------------------------- 视图切换

    private void showLogin() {
        rootView.removeAllViews();
        rootView.addView(loginView);
        startQrLogin();
    }

    private void showMain() {
        rootView.removeAllViews();
        rootView.addView(mainView);
    }

    private void checkSession() {
        if (BiliHttp.isLogged()) {
            showMain();
            loadAccount();
        } else {
            showLogin();
        }
    }

    private void saveCookie() {
        prefs.edit().putString(K_COOKIE, BiliHttp.getCookie()).commit();
    }

    // ---------------------------------------------------------------- 登录

    private View buildLoginView() {
        LinearLayout root = vbox();
        root.setBackgroundColor(BG);
        root.setPadding(mm(S3), mm(S3), mm(S3), mm(S3));

        // ---- 品牌区 ----
        LinearLayout brand = hbox();
        IconButton logo = new IconButton(this, mm(13), Icons.NOTE, WHITE, BRAND, true, 0.56f);
        brand.addView(logo);

        LinearLayout brandText = vbox();
        LinearLayout.LayoutParams lpBrandText = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpBrandText.leftMargin = mm(S3);
        brandText.addView(tvLine("哔哩哔哩 · 车机版", HEAD_MM, TEXT, true));
        brandText.addView(tvLine("登录后播放你的收藏夹", CAPTION_MM, TEXT_3, false));
        brand.addView(brandText, lpBrandText);

        LinearLayout.LayoutParams lpBrand = lpMatch();
        lpBrand.bottomMargin = mm(S3);
        root.addView(brand, lpBrand);

        // ---- 扫码卡片 ----
        LinearLayout qrCard = card(S4);
        qrCard.addView(tv("扫码登录", HEAD_MM, TEXT, true));

        FrameLayout qrFrame = new FrameLayout(this);
        qrFrame.setBackground(rrect(WHITE, RADIUS_MM));
        qrFrame.setPadding(mm(S2), mm(S2), mm(S2), mm(S2));
        ivQr = new RoundedImageView(this, mm(S1));
        ivQr.setBackgroundColor(WHITE);
        FrameLayout.LayoutParams lpQr = new FrameLayout.LayoutParams(mm(QR_MM), mm(QR_MM));
        lpQr.gravity = Gravity.CENTER;
        qrFrame.addView(ivQr, lpQr);

        LinearLayout.LayoutParams lpQrFrame = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpQrFrame.gravity = Gravity.CENTER_HORIZONTAL;
        lpQrFrame.topMargin = mm(S4);
        lpQrFrame.bottomMargin = mm(S3);
        qrCard.addView(qrFrame, lpQrFrame);

        tvQrHint = tv("请用哔哩哔哩 App 扫码", SUB_MM, TEXT_2, false);
        tvQrHint.setGravity(Gravity.CENTER);
        tvQrHint.setMaxLines(2);
        qrCard.addView(tvQrHint);

        TextView btnRefresh = pill("刷新二维码", SURFACE_2, SURFACE_3, TEXT, TOUCH_MM);
        LinearLayout.LayoutParams lpRefresh = lpMatch();
        lpRefresh.topMargin = mm(S3);
        qrCard.addView(btnRefresh, lpRefresh);
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startQrLogin();
            }
        });

        // ---- 状态 ----
        LinearLayout statusRow = hbox();
        LinearLayout.LayoutParams lpStatusRow = lpMatch();
        lpStatusRow.topMargin = mm(S3);
        statusRow.setLayoutParams(lpStatusRow);

        loginProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        loginProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams lpProg = lpWrap();
        lpProg.rightMargin = mm(S2);
        statusRow.addView(loginProgress, lpProg);

        tvLoginStatus = tv("正在准备…", CAPTION_MM, TEXT_3, false);
        tvLoginStatus.setMaxLines(2);
        statusRow.addView(tvLoginStatus, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        qrCard.addView(statusRow);

        // ---- 说明卡片 ----
        LinearLayout tips = card(S4);
        tips.addView(tv("关于这个应用", HEAD_MM, TEXT, true));
        String[] lines = {
                "把 B 站收藏夹当音乐播放器用，播放的是视频里的音频。",
                "音频会先下载并转换成车机能播的格式，第一首会慢几秒。",
                "登录状态只保存在这台车机上，不会发给任何第三方。",
                "未登录也能用，但只能播放公开视频。"
        };
        for (int i = 0; i < lines.length; i++) {
            TextView t = tv("· " + lines[i], CAPTION_MM, TEXT_3, false);
            t.setMaxLines(3);
            LinearLayout.LayoutParams lp = lpMatch();
            lp.topMargin = mm(i == 0 ? S3 : S2);
            tips.addView(t, lp);
        }

        root.addView(qrCard, lpMatch());
        LinearLayout.LayoutParams lpTips = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lpTips.topMargin = mm(S3);
        root.addView(tips, lpTips);
        return root;
    }

    private void setLoginStatus(String s, boolean busy) {
        if (tvLoginStatus != null) {
            tvLoginStatus.setText(s);
        }
        if (loginProgress != null) {
            loginProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
    }

    private void stopQrPolling() {
        qrPolling = false;
    }

    private void startQrLogin() {
        if (qrPolling) {
            return;
        }
        qrPolling = true;
        setLoginStatus("正在生成二维码…", true);
        tvQrHint.setText("正在生成二维码…");

        new Thread(new Runnable() {
            @Override
            public void run() {
                String err = null;
                String[] res = null;
                try {
                    res = BiliApi.qrCreate();
                } catch (Throwable t) {
                    err = t.getMessage() == null ? t.toString() : t.getMessage();
                    Log.w(TAG, "qrCreate failed", t);
                }
                final String error = err;
                final String[] out = res;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (error != null || out == null) {
                            qrPolling = false;
                            tvQrHint.setText("二维码生成失败");
                            setLoginStatus("二维码生成失败：" + error, false);
                            return;
                        }
                        try {
                            ivQr.setImageBitmap(renderQr(out[0]));
                            tvQrHint.setText("请用哔哩哔哩 App 扫码");
                            setLoginStatus("等待扫码…", false);
                        } catch (Throwable t) {
                            qrPolling = false;
                            setLoginStatus("二维码渲染失败：" + t.getMessage(), false);
                            return;
                        }
                        pollQr(out[1]);
                    }
                });
            }
        }).start();
    }

    private void pollQr(final String key) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                while (qrPolling) {
                    int state;
                    String[] cookie = new String[1];
                    try {
                        state = BiliApi.qrPoll(key, cookie);
                    } catch (Throwable t) {
                        final String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                qrPolling = false;
                                setLoginStatus("扫码轮询失败：" + msg, false);
                            }
                        });
                        return;
                    }

                    if (state == BiliApi.QR_SUCCESS) {
                        final String ck = cookie[0];
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                qrPolling = false;
                                if (ck != null && ck.indexOf("SESSDATA=") >= 0) {
                                    BiliHttp.setCookie(ck);
                                    saveCookie();
                                    onLoginSuccess();
                                } else {
                                    setLoginStatus("登录成功但未取到登录凭证", false);
                                }
                            }
                        });
                        return;
                    }
                    if (state == BiliApi.QR_EXPIRED) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                qrPolling = false;
                                tvQrHint.setText("二维码已过期，请点刷新");
                                setLoginStatus("二维码已过期", false);
                            }
                        });
                        return;
                    }
                    final int st = state;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (st == BiliApi.QR_SCANNED) {
                                tvQrHint.setText("已扫码，请在手机上确认登录");
                                setLoginStatus("已扫码，等待确认…", false);
                            }
                        }
                    });

                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
            }
        }).start();
    }

    private void onLoginSuccess() {
        showMain();
        toast("登录成功");
        loadAccount();
    }

    private Bitmap renderQr(String content) {
        boolean[][] m = QrEncoder.encode(content, 3);
        int n = m.length;
        int scale = Math.max(1, mm(QR_MM) / n);
        int px = n * scale;
        Bitmap bmp = Bitmap.createBitmap(px, px, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.WHITE);
        Paint p = new Paint();
        p.setColor(Color.BLACK);
        p.setStyle(Paint.Style.FILL);
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (m[y][x]) {
                    c.drawRect(x * scale, y * scale, (x + 1) * scale, (y + 1) * scale, p);
                }
            }
        }
        return bmp;
    }

    // ---------------------------------------------------------------- 账号

    private void loadAccount() {
        setStatus("正在读取账号信息…", true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                BiliApi.Account a = null;
                String err = null;
                try {
                    a = BiliApi.account();
                } catch (Throwable t) {
                    err = t.getMessage();
                    Log.w(TAG, "account failed", t);
                }
                final BiliApi.Account acc = a;
                final String error = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (acc == null) {
                            setStatus("读取账号失败：" + error, false);
                            // 仍允许游客浏览
                            return;
                        }
                        account = acc;
                        refreshAccountBar();
                        if (!acc.logged) {
                            setStatus("未登录，Cookie 可能已失效", false);
                            return;
                        }
                        loadFolders();
                    }
                });
            }
        }).start();
    }

    private void refreshAccountBar() {
        if (account == null || !account.logged) {
            tvAccount.setText("未登录");
            tvAccount.setTextColor(TEXT_2);
            tvVip.setVisibility(View.GONE);
            tvAvatarInitial.setText("?");
            CoverLoader.load(ivAvatar, "", mm(13));
        } else {
            String name = account.nickname.length() > 0
                    ? account.nickname : ("UID " + account.mid);
            tvAccount.setText(name);
            tvAccount.setTextColor(TEXT);
            tvAvatarInitial.setText(name.substring(0, 1).toUpperCase());
            if (account.vipStatus > 0) {
                tvVip.setText(account.vipLabel.length() > 0 ? account.vipLabel : "大会员");
                tvVip.setVisibility(View.VISIBLE);
            } else {
                tvVip.setVisibility(View.GONE);
            }
            CoverLoader.load(ivAvatar, account.avatar, mm(13));
        }
        btnQuality.setText(BiliApi.qualityLabel(svc == null ? BiliApi.Q_192 : svc.getQuality()));
    }

    private void confirmLogout() {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = dialogBox("退出登录");
        TextView msg = tv("退出后收藏夹将无法读取，需要重新扫码。", SUB_MM, TEXT_2, false);
        msg.setMaxLines(3);
        LinearLayout.LayoutParams lpMsg = lpMatch();
        lpMsg.topMargin = mm(S3);
        box.addView(msg, lpMsg);

        LinearLayout row = hbox();
        LinearLayout.LayoutParams lpRow = lpMatch();
        lpRow.topMargin = mm(S4);
        row.setLayoutParams(lpRow);

        TextView cancel = pill("取消", SURFACE_2, SURFACE_3, TEXT_2, TOUCH_MM);
        cancel.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        row.addView(cancel);

        TextView ok = pill("退出", BRAND, BRAND_DIM, WHITE, TOUCH_MM);
        LinearLayout.LayoutParams lpOk = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpOk.leftMargin = mm(S2);
        ok.setLayoutParams(lpOk);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                BiliHttp.setCookie("");
                saveCookie();
                if (svc != null) {
                    svc.setQueue(new ArrayList<Track>(), -1);
                }
                tracks.clear();
                folders.clear();
                account = null;
                showLogin();
            }
        });
        row.addView(ok);
        box.addView(row);

        d.setContentView(box);
        showDialog(d);
    }

    private LinearLayout dialogBox(String title) {
        LinearLayout box = vbox();
        box.setBackground(rrect(SURFACE, RADIUS_MM));
        box.setPadding(mm(S5), mm(S5), mm(S5), mm(S5));
        box.addView(tv(title, HEAD_MM, TEXT, true));
        return box;
    }

    private void showDialog(Dialog d) {
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) (screenW * 0.82f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
        if (w != null) {
            w.setLayout((int) (screenW * 0.82f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    // ---------------------------------------------------------------- 收藏夹

    private void loadFolders() {
        if (account == null || account.mid <= 0) {
            setStatus("未登录，无法读取收藏夹", false);
            return;
        }
        setStatus("正在读取收藏夹…", true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<BiliApi.FavFolder> list = null;
                String err = null;
                try {
                    list = BiliApi.favFolders(account.mid);
                } catch (Throwable t) {
                    err = t.getMessage();
                    Log.w(TAG, "favFolders failed", t);
                }
                final List<BiliApi.FavFolder> res = list;
                final String error = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (res == null) {
                            setStatus("读取收藏夹失败：" + error, false);
                            return;
                        }
                        folders.clear();
                        folders.addAll(res);
                        rebuildFolderChips();
                        if (folders.isEmpty()) {
                            setStatus("没有找到收藏夹", false);
                            return;
                        }
                        loadFolder(folderPage == 1 && currentFavId > 0
                                ? currentFavId : folders.get(0).id, 1, false);
                    }
                });
            }
        }).start();
    }

    private void rebuildFolderChips() {
        favChipRow.removeAllViews();
        for (int i = 0; i < folders.size(); i++) {
            final BiliApi.FavFolder f = folders.get(i);
            boolean active = f.id == currentFavId;
            TextView chip = pill(f.title + "  " + f.count,
                    active ? BRAND : SURFACE_2,
                    active ? BRAND_DIM : SURFACE_3,
                    active ? WHITE : TEXT_2,
                    TOUCH_MM - 2);
            chip.setMaxLines(1);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = lpWrap();
            if (i > 0) {
                lp.leftMargin = mm(S2);
            }
            favChipRow.addView(chip, lp);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (f.id != currentFavId) {
                        loadFolder(f.id, 1, false);
                    }
                }
            });
        }
    }

    /** 载入收藏夹内容。 */
    private void loadFolder(final long favId, final int pn, final boolean append) {
        if (loadingMore) {
            return;
        }
        loadingMore = true;
        setStatus("正在读取视频…", true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<Track> list = null;
                String err = null;
                try {
                    list = BiliApi.favContents(favId, pn);
                } catch (Throwable t) {
                    err = t.getMessage();
                    Log.w(TAG, "favContents failed", t);
                }
                final List<Track> res = list;
                final String error = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        loadingMore = false;
                        if (res == null) {
                            setStatus("读取视频失败：" + error, false);
                            return;
                        }
                        currentFavId = favId;
                        folderPage = pn;
                        if (append) {
                            tracks.addAll(res);
                        } else {
                            tracks.clear();
                            tracks.addAll(res);
                        }
                        folderHasMore = res.size() >= 40;
                        String name = "视频";
                        for (int i = 0; i < folders.size(); i++) {
                            if (folders.get(i).id == favId) {
                                name = folders.get(i).title;
                                break;
                            }
                        }
                        tvListTitle.setText(name);
                        tvListCount.setText(tracks.size() + " 个" + (folderHasMore ? "（下滑加载更多）" : ""));
                        rebuildFolderChips();
                        adapter.notifyDataSetChanged();
                        setStatus(res.isEmpty() ? "这个收藏夹是空的" : "就绪", false);
                    }
                });
            }
        }).start();
    }

    // ---------------------------------------------------------------- 播放

    private void playAt(int position) {
        if (svc == null) {
            toast("播放服务尚未就绪");
            return;
        }
        if (position < 0 || position >= tracks.size()) {
            return;
        }
        final Track t = tracks.get(position);
        if (t.invalid) {
            toast("该视频已失效或被设为私密");
            return;
        }

        // 收藏夹里只有 avid，cid 要现场取；多 P 视频会展开成多首
        setStatus("正在解析视频…", true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<Track> pages = null;
                String err = null;
                try {
                    pages = BiliApi.pages(t);
                } catch (Throwable e) {
                    err = e.getMessage();
                    Log.w(TAG, "pages failed", e);
                }
                final List<Track> res = pages;
                final String error = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (res == null || res.isEmpty()) {
                            setStatus("解析失败：" + (error == null ? "无分P信息" : error), false);
                            return;
                        }
                        // pages() 返回的是新对象：多 P 视频要把原条目替换成展开后的多条，
                        // 单 P 视频也要替换（否则原条目没有 cid，播放会失败）。
                        // 统一按 key 定位，不依赖对象同一性 —— indexOf 用的是 equals，
                        // 新对象永远匹配不上，会导致点任何一首都被当成第一首。
                        int at = indexOfKey(tracks, t.key());
                        if (at >= 0) {
                            tracks.remove(at);
                            tracks.addAll(at, res);
                            adapter.notifyDataSetChanged();
                            tvListCount.setText(tracks.size() + " 个"
                                    + (folderHasMore ? "（下滑加载更多）" : ""));
                        }
                        int start = indexOfKey(tracks, res.get(0).key());
                        if (start < 0) {
                            start = 0;
                        }
                        svc.setQueue(new ArrayList<Track>(tracks), start);
                        setStatus("正在准备播放…", false);
                    }
                });
            }
        }).start();
    }

    /** 按 key（bvid + cid）找下标。 */
    private static int indexOfKey(List<Track> list, String key) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).key().equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private void togglePlay() {
        if (svc == null) {
            return;
        }
        if (svc.getQueue().isEmpty()) {
            if (!tracks.isEmpty()) {
                playAt(0);
            } else {
                toast("列表为空");
            }
            return;
        }
        svc.toggle();
    }

    private void showQualityDialog() {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = dialogBox("音质");
        final int[] options = {BiliApi.Q_192, BiliApi.Q_132, BiliApi.Q_64};
        final String[] labels = {"192K 高音质", "132K 均衡", "64K 省流量"};
        final String[] hints = {"推荐，流量充足时用", "音质与流量折中", "车机网络不佳时用"};
        int cur = svc == null ? BiliApi.Q_192 : svc.getQuality();

        for (int i = 0; i < options.length; i++) {
            final int q = options[i];
            boolean active = q == cur;
            LinearLayout row = hbox();
            row.setBackground(pressable(active ? SURFACE_2 : SURFACE, SURFACE_3, RADIUS_MM));
            row.setPadding(mm(S3), mm(S3), mm(S3), mm(S3));

            LinearLayout textCol = vbox();
            textCol.addView(tvLine(labels[i], SUB_MM, active ? BRAND : TEXT, active));
            textCol.addView(tvLine(hints[i], CAPTION_MM, TEXT_3, false));
            row.addView(textCol, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (active) {
                IconButton check = new IconButton(this, mm(10), Icons.CHECK,
                        BRAND, Color.TRANSPARENT, false, 0.6f);
                check.setClickable(false);
                row.addView(check);
            }

            LinearLayout.LayoutParams lp = lpMatch();
            lp.topMargin = mm(i == 0 ? S3 : S2);
            box.addView(row, lp);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (svc != null) {
                        svc.setQuality(q);
                        btnQuality.setText(BiliApi.qualityLabel(q));
                        toast("已切换，下次播放生效");
                    }
                    d.dismiss();
                }
            });
        }

        d.setContentView(box);
        showDialog(d);
    }

    // ---------------------------------------------------------------- 主视图

    private View buildMainView() {
        LinearLayout root = vbox();
        root.setBackgroundColor(BG);
        root.setPadding(mm(S3), mm(S3), mm(S3), mm(S3));

        // ================= 顶部：账号 =================
        LinearLayout head = hbox();

        FrameLayout avatarBox = new FrameLayout(this);
        avatarBox.setBackground(rrect(SURFACE_3, 7f));
        ivAvatar = new RoundedImageView(this, mm(7f));
        tvAvatarInitial = tv("?", BODY_MM, TEXT_2, true);
        tvAvatarInitial.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams lpAvatar = new FrameLayout.LayoutParams(mm(13), mm(13));
        avatarBox.addView(tvAvatarInitial, lpAvatar);
        avatarBox.addView(ivAvatar, lpAvatar);
        head.addView(avatarBox);

        LinearLayout nameCol = vbox();
        LinearLayout.LayoutParams lpName = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpName.leftMargin = mm(S3);
        tvAccount = tvLine("未登录", SUB_MM, TEXT_2, true);
        nameCol.addView(tvAccount);

        tvVip = tv("大会员", CAPTION_MM, GOLD, true);
        tvVip.setVisibility(View.GONE);
        nameCol.addView(tvVip);
        head.addView(nameCol, lpName);

        btnQuality = pill(BiliApi.qualityLabel(BiliApi.Q_192), SURFACE_2, SURFACE_3,
                TEXT, TOUCH_MM - 2);
        btnQuality.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showQualityDialog();
            }
        });
        head.addView(btnQuality);

        IconButton btnLogout = new IconButton(this, mm(TOUCH_MM - 2), Icons.LOGOUT,
                TEXT_2, SURFACE_2, true, 0.5f);
        LinearLayout.LayoutParams lpOut = lpWrap();
        lpOut.leftMargin = mm(S2);
        btnLogout.setLayoutParams(lpOut);
        btnLogout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmLogout();
            }
        });
        head.addView(btnLogout);
        root.addView(head, lpMatch());

        // ================= 收藏夹切换 =================
        favChipRow = hbox();
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setVerticalScrollBarEnabled(false);
        hsv.addView(favChipRow, lpWrap());
        LinearLayout.LayoutParams lpHsv = lpMatch();
        lpHsv.topMargin = mm(S3);
        root.addView(hsv, lpHsv);

        // ================= 分区标题 =================
        LinearLayout sectionRow = hbox();
        LinearLayout.LayoutParams lpSection = lpMatch();
        lpSection.topMargin = mm(S4);
        sectionRow.setLayoutParams(lpSection);

        tvListTitle = tvLine("视频", HEAD_MM, TEXT, true);
        sectionRow.addView(tvListTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvListCount = tvLine("", CAPTION_MM, TEXT_3, false);
        sectionRow.addView(tvListCount);

        TextView btnPlayAll = pill("播放全部", BRAND, BRAND_DIM, WHITE, TOUCH_MM - 3);
        LinearLayout.LayoutParams lpPlayAll = lpWrap();
        lpPlayAll.leftMargin = mm(S3);
        btnPlayAll.setLayoutParams(lpPlayAll);
        btnPlayAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (tracks.isEmpty()) {
                    toast("列表为空");
                    return;
                }
                playAt(0);
            }
        });
        sectionRow.addView(btnPlayAll);
        root.addView(sectionRow);

        // ================= 列表 =================
        LinearLayout.LayoutParams lpContent = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lpContent.topMargin = mm(S2);

        listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(mm(S1));
        listView.setSelector(new ColorDrawable(0x00000000));
        listView.setVerticalScrollBarEnabled(false);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                playAt(position);
            }
        });
        // 滑到底部自动加载下一页
        listView.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
            }

            @Override
            public void onScroll(AbsListView view, int first, int visible, int total) {
                if (total > 0 && first + visible >= total && folderHasMore && !loadingMore) {
                    loadFolder(currentFavId, folderPage + 1, true);
                }
            }
        });
        adapter = new TrackAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, lpContent);

        // ================= 正在播放（唯一视觉焦点）=================
        LinearLayout panel = card(S4);
        LinearLayout.LayoutParams lpPanel = lpMatch();
        lpPanel.topMargin = mm(S3);
        root.addView(panel, lpPanel);

        LinearLayout nowRow = hbox();
        ivNowCover = new RoundedImageView(this, mm(S2));
        ivNowCover.setBackground(rrect(SURFACE_3, S2));
        nowRow.addView(ivNowCover, new LinearLayout.LayoutParams(
                mm(COVER_NOW_MM), mm(COVER_NOW_MM)));

        LinearLayout nowText = vbox();
        LinearLayout.LayoutParams lpNowText = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpNowText.leftMargin = mm(S3);
        tvNowTitle = tv("未在播放", DISPLAY_MM, TEXT, true);
        tvNowTitle.setMaxLines(2);
        tvNowTitle.setEllipsize(TextUtils.TruncateAt.END);
        nowText.addView(tvNowTitle);

        tvNowSub = tvLine("点列表里的视频开始播放", SUB_MM, TEXT_2, false);
        LinearLayout.LayoutParams lpNowSub = lpWrap();
        lpNowSub.topMargin = mm(S1);
        nowText.addView(tvNowSub, lpNowSub);

        tvNowQuality = tvLine("", CAPTION_MM, GOLD, false);
        tvNowQuality.setVisibility(View.GONE);
        LinearLayout.LayoutParams lpNowQ = lpWrap();
        lpNowQ.topMargin = mm(S1);
        nowText.addView(tvNowQuality, lpNowQ);
        nowRow.addView(nowText, lpNowText);
        panel.addView(nowRow);

        // ---- 缓冲进度（下载并转换音频时显示）----
        LinearLayout cacheRow = hbox();
        LinearLayout.LayoutParams lpCacheRow = lpMatch();
        lpCacheRow.topMargin = mm(S2);
        cacheRow.setLayoutParams(lpCacheRow);

        cacheBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        cacheBar.setMax(100);
        cacheBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams lpCacheBar = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cacheRow.addView(cacheBar, lpCacheBar);

        tvCache = tv("", CAPTION_MM, TEXT_3, false);
        tvCache.setVisibility(View.GONE);
        LinearLayout.LayoutParams lpCacheText = lpWrap();
        lpCacheText.leftMargin = mm(S2);
        cacheRow.addView(tvCache, lpCacheText);
        panel.addView(cacheRow);

        // ---- 播放进度 ----
        LinearLayout progRow = hbox();
        LinearLayout.LayoutParams lpProgRow = lpMatch();
        lpProgRow.topMargin = mm(S3);
        progRow.setLayoutParams(lpProgRow);

        tvPos = tv("0:00", CAPTION_MM, TEXT_3, false);
        progRow.addView(tvPos);

        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        styleSeekBar(seekBar);
        LinearLayout.LayoutParams lpSeek = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpSeek.leftMargin = mm(S3);
        lpSeek.rightMargin = mm(S3);
        seekBar.setLayoutParams(lpSeek);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                userSeeking = true;
                if (svc != null) {
                    svc.setUserSeeking(true);
                }
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                userSeeking = false;
                if (svc != null) {
                    svc.setUserSeeking(false);
                    Track cur = svc.current();
                    if (cur != null && cur.duration > 0) {
                        svc.seekTo((int) (cur.duration * bar.getProgress() / 1000L));
                    }
                }
            }
        });
        progRow.addView(seekBar);

        tvDur = tv("0:00", CAPTION_MM, TEXT_3, false);
        progRow.addView(tvDur);
        panel.addView(progRow);

        // ---- 控制 ----
        LinearLayout ctrl = hbox();
        LinearLayout.LayoutParams lpCtrl = lpMatch();
        lpCtrl.topMargin = mm(S3);
        ctrl.setLayoutParams(lpCtrl);

        IconButton btnPrev = new IconButton(this, mm(TOUCH_MM + 1), Icons.PREV,
                TEXT, SURFACE_2, true, 0.44f);
        btnPrev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) {
                    svc.prev();
                }
            }
        });
        ctrl.addView(btnPrev);

        btnPlay = new IconButton(this, mm(TOUCH_MM + 7), Icons.PLAY, WHITE, BRAND, true, 0.44f);
        LinearLayout.LayoutParams lpPlay = lpWrap();
        lpPlay.leftMargin = mm(S4);
        lpPlay.rightMargin = mm(S4);
        btnPlay.setLayoutParams(lpPlay);
        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                togglePlay();
            }
        });
        ctrl.addView(btnPlay);

        IconButton btnNext = new IconButton(this, mm(TOUCH_MM + 1), Icons.NEXT,
                TEXT, SURFACE_2, true, 0.44f);
        btnNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) {
                    svc.next();
                }
            }
        });
        ctrl.addView(btnNext);

        View spacer = new View(this);
        ctrl.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        panel.addView(ctrl);

        // ================= 状态条 =================
        LinearLayout statusRow = hbox();
        LinearLayout.LayoutParams lpStatus = lpMatch();
        lpStatus.topMargin = mm(S2);
        statusRow.setLayoutParams(lpStatus);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams lpProg = lpWrap();
        lpProg.rightMargin = mm(S2);
        statusRow.addView(progress, lpProg);

        tvStatus = tvLine("就绪", CAPTION_MM, TEXT_3, false);
        statusRow.addView(tvStatus, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvScreen = tv(screenW + "×" + screenH + " · 10.4″", CAPTION_MM, TEXT_3, false);
        tvScreen.setMaxLines(1);
        statusRow.addView(tvScreen);
        root.addView(statusRow);

        return root;
    }

    private void styleSeekBar(SeekBar bar) {
        int h = mm(S1);

        GradientDrawable track = new GradientDrawable();
        track.setColor(LINE);
        track.setCornerRadius(h);

        GradientDrawable done = new GradientDrawable();
        done.setColor(BRAND);
        done.setCornerRadius(h);

        ClipDrawable clip = new ClipDrawable(done, Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable layer = new LayerDrawable(
                new android.graphics.drawable.Drawable[]{track, clip});
        layer.setId(0, android.R.id.background);
        layer.setId(1, android.R.id.progress);
        bar.setProgressDrawable(layer);

        bar.setThumb(new ThumbDrawable(mm(S3), WHITE, BRAND));
        bar.setThumbOffset(0);
        bar.setMinimumHeight(mm(S3));
    }

    /** 圆形滑块：白芯 + 品牌色描边，深色背景上清晰可辨。 */
    private static class ThumbDrawable extends android.graphics.drawable.Drawable {
        private final float radius;
        private final int fill;
        private final int ring;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ThumbDrawable(float radius, int fill, int ring) {
            this.radius = radius;
            this.fill = fill;
            this.ring = ring;
        }

        @Override
        public int getIntrinsicWidth() {
            return (int) (radius * 2);
        }

        @Override
        public int getIntrinsicHeight() {
            return (int) (radius * 2);
        }

        @Override
        public void draw(Canvas c) {
            float cx = getBounds().exactCenterX();
            float cy = getBounds().exactCenterY();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ring);
            c.drawCircle(cx, cy, radius, paint);
            paint.setColor(fill);
            c.drawCircle(cx, cy, radius * 0.62f, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            paint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    // ---------------------------------------------------------------- 列表

    private int currentIndex() {
        if (svc == null) {
            return -1;
        }
        Track cur = svc.current();
        if (cur == null) {
            return -1;
        }
        return indexOfKey(tracks, cur.key());
    }

    private class TrackAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return tracks.size();
        }

        @Override
        public Object getItem(int position) {
            return tracks.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            RowHolder h;
            if (convertView == null) {
                LinearLayout row = hbox();
                row.setPadding(mm(S3), 0, mm(S3), 0);
                row.setMinimumHeight(mm(ROW_MM));

                FrameLayout idxBox = new FrameLayout(MainActivity.this);
                TextView idx = tv("", CAPTION_MM, TEXT_3, false);
                idx.setGravity(Gravity.CENTER);
                FrameLayout.LayoutParams lpIdx = new FrameLayout.LayoutParams(mm(8), mm(ROW_MM));
                idxBox.addView(idx, lpIdx);
                IconButton playing = new IconButton(MainActivity.this, mm(8), Icons.NOTE,
                        BRAND, Color.TRANSPARENT, false, 0.9f);
                playing.setClickable(false);
                playing.setVisibility(View.GONE);
                idxBox.addView(playing, lpIdx);
                row.addView(idxBox);

                RoundedImageView cover = new RoundedImageView(MainActivity.this, mm(S2));
                cover.setBackground(rrect(SURFACE_3, S2));
                LinearLayout.LayoutParams lpCover = new LinearLayout.LayoutParams(
                        mm(COVER_ROW_MM), mm(COVER_ROW_MM));
                lpCover.leftMargin = mm(S2);
                row.addView(cover, lpCover);

                LinearLayout textCol = vbox();
                TextView title = tvLine("", BODY_MM, TEXT, false);
                TextView sub = tvLine("", CAPTION_MM, TEXT_3, false);
                LinearLayout.LayoutParams lpSub = lpWrap();
                lpSub.topMargin = mm(0.8f);
                textCol.addView(title);
                textCol.addView(sub, lpSub);
                LinearLayout.LayoutParams lpText = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lpText.leftMargin = mm(S3);
                row.addView(textCol, lpText);

                TextView dur = tvLine("", CAPTION_MM, TEXT_3, false);
                dur.setGravity(Gravity.RIGHT);
                row.addView(dur);

                h = new RowHolder();
                h.row = row;
                h.idx = idx;
                h.playing = playing;
                h.cover = cover;
                h.title = title;
                h.sub = sub;
                h.dur = dur;
                row.setTag(h);
                convertView = row;
            } else {
                h = (RowHolder) convertView.getTag();
            }

            Track t = tracks.get(position);
            boolean active = (position == currentIndex());

            h.idx.setText(String.valueOf(position + 1));
            h.idx.setVisibility(active ? View.GONE : View.VISIBLE);
            h.playing.setVisibility(active ? View.VISIBLE : View.GONE);

            h.title.setText(t.title);
            h.title.setTextColor(active ? BRAND : (t.invalid ? TEXT_3 : TEXT));
            h.sub.setText(t.invalid ? "已失效" : (t.author == null ? "" : t.author));
            h.sub.setTextColor(t.invalid ? BRAND : TEXT_3);
            h.dur.setText(Track.fmtDuration(t.duration));

            // 背景每次新建：共享同一个 StateListDrawable 会让复用的行串色
            h.row.setBackground(pressable(active ? SURFACE_2 : SURFACE, SURFACE_3, S2));
            CoverLoader.load(h.cover, t.cover, mm(COVER_ROW_MM));
            return convertView;
        }
    }

    private static class RowHolder {
        LinearLayout row;
        TextView idx;
        IconButton playing;
        RoundedImageView cover;
        TextView title;
        TextView sub;
        TextView dur;
    }
}
