package com.jiuyue.lanmesh.ui;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ImageView;
import android.graphics.Bitmap;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;

import com.jiuyue.lanmesh.R;
import java.io.File;
import com.jiuyue.lanmesh.core.History;
import com.jiuyue.lanmesh.core.ClipSync;
import com.jiuyue.lanmesh.model.Peer;
import com.jiuyue.lanmesh.model.ChatMessage;
import com.jiuyue.lanmesh.core.AppCore;
import com.jiuyue.lanmesh.core.Bus;
import com.jiuyue.lanmesh.core.Const;
import com.jiuyue.lanmesh.core.Util;
import com.jiuyue.lanmesh.net.NetService;
import com.jiuyue.lanmesh.net.P2pManager;

import java.util.LinkedList;
import java.util.List;
import java.util.Queue;

/**
 * 主界面：底部导航在「局域网 / P2P / 设置」之间切换。
 *
 * 三个页面用同一 Activity 内的 View 切换，而不是 Fragment：
 *  - API 19 低端机上省掉 Fragment 事务与额外生命周期开销；
 *  - 三个页面都需要常驻监听 Bus 事件，同一 Activity 更简单。
 *
 * P2P 入口始终可见；点击时才做版本门禁与能力探测（见 P2pGate）。
 */
public class MainActivity extends AppCompatActivity implements Bus.Listener {

    private static final int REQ_NOTIFICATION = 4101;
    private static final int REQ_SCAN_JOIN = 4301;
    private static final int REQ_TREE = 4401;
    private static final int REQ_P2P_FILE = 4402;
    /** P2P 页：选文件夹（打包后走普通文件通道） */
    private static final int REQ_P2P_DIR = 4403;
    private static final int REQ_SCAN_ANSWER = 4302;
    /** 扫"局域网直连"二维码 */
    private static final int REQ_SCAN_LAN = 4503;
    private static final int REQ_CAMERA = 4303;
    private boolean pendingScanAnswer = false;
    private static final String STATE_TAB = "current_tab";
    private static final String STATE_SCAN_ANSWER = "scan_answer";
    private static final String STATE_DAV_PENDING = "dav_pending";

    private static final int TAB_LAN = 0;
    private static final int TAB_P2P = 1;
    private static final int TAB_SETTINGS = 2;
    private static final int TAB_TOOLS = 3;

    private AppCore core;
    private PeerAdapter adapter;
    private ListView listView;
    private TextView tvEmpty;
    private TextView tvCount;

    private PanelPager pager;
    private View segWrap;
    private NavPill segSlider;
    /** 底部导航按下时选中图标的额外放大比例；0 为静息。 */
    private float navPressBoost = 0f;
    private int navPressKey = -1;
    private android.animation.ValueAnimator navPressAnim;
    private View segTabs;
    private View navContainer;
    private View navScrim;
    private View navLan;
    private View navTools;
    private View navP2p;
    private View navSettings;
    private ImageView ivLan;
    private ImageView ivP2p;
    private ImageView ivSettings;
    private TextView tvNavLan;
    private TextView tvNavP2p;
    private TextView tvNavSettings;

    private TextView btnP2pOffer;
    private TextView btnP2pJoin;
    private TextView btnP2pAnswer;
    private TextView btnP2pClose;
    private TextView tvP2pLog;
    private TextView btnP2pClearLog;
    private TextView btnP2pShowCode;
    private TextView btnP2pSend;
    private android.widget.EditText etP2pText;
    private View p2pSendBar;
    private TextView tvP2pState;
    private TextView tvP2pRetry;
    private boolean probing = false;
    private boolean p2pProbed = false;

    private TextView segFollow;
    private TextView segLight;
    private TextView segDark;
    private View themeSeg;
    private View themeSlider;
    private TextView[] themeLabels;
    private float themeProgress;
    private boolean themeSliderInited = false;
    private int navStep = 0;
    private android.animation.ValueAnimator themeAnim;
    private TextView tvSettingsNickname;
    private TextView tvShortId;
    private TextView tvAddress;
    private TextView tvAbout;
    private com.jiuyue.lanmesh.ui.AnimSwitch swAutoAccept;
    private com.jiuyue.lanmesh.ui.AnimSwitch swEnc;
    private com.jiuyue.lanmesh.ui.AnimSwitch swAutoClip;
    private TextView tvEncPass;
    private boolean updatingEnc;
    private boolean updatingAutoClip;
    private boolean updatingAutoAccept = false;
    private TextView tvDownloadHint;
    private TextView tvSaveTree;
    private View pageP2p;
    private View pageLan;
    private View pageTools;
    private View pageSettings;
    private com.jiuyue.lanmesh.ui.AnimSwitch swLanMain;
    private TextView tvLanState;
    private boolean updatingLanMain = false;
    private View pageRow;
    private TextView tvBatteryState;
    private com.jiuyue.lanmesh.ui.AnimSwitch swToolsWeb;

    /** 当前已经停稳的页索引（-1 = 还没首次落定）。用来分辨"首次进场"与普通滑动落定。 */
    private int settledPage = -1;
    private boolean firstPageRevealPending = true;
    private String lastCountText;
    private android.animation.ValueAnimator bannerAnim;

    private int currentTab = TAB_LAN;
    private final Queue<NetService.TrustRequest> trustQueue = new LinkedList<NetService.TrustRequest>();
    private boolean trustShowing = false;
    private String cachedIp;
    private String cachedTreeUriForName;
    /** LocalSend 列表没有 TTL 推送，靠定时 sync + 自己周期性 announce 维持 */
    private final android.os.Handler lsTickHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private int lsTickCount;
    private final Runnable lsTick = new Runnable() {
        @Override
        public void run() {
            syncLsPeers();
            // announce 保持 ~40 秒一次；但 syncLsPeers 必须比 Peer 的 30 秒过期窗口更密，
            // 否则已发现的 LocalSend 设备每 45 秒里有 15 秒会被显示成"现在不在线"。
            if ((lsTickCount++ % 4) == 0) {
                com.jiuyue.lanmesh.net.ls.LsDiscovery d = core.lsDiscovery();
                if (d != null) d.announce();
            }
            lsTickHandler.postDelayed(this, 10000);
        }
    };
    private String cachedTreeName;
    private static boolean notifAsked = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        core = AppCore.get(this);
        cachedIp = Util.localIpv4(this);

        bindViews();
        Ui.applyEdgeToEdge(this, findViewById(R.id.main_root));
        setupFloatingNav();

        // 冷启动一律回局域网；只有同一进程内的 recreate（主题切换）才沿用原页。
        // lastTabMemory 是静态字段，进程重启后自然为 -1。
        if (AppCore.lastTabMemory >= 0) {
            currentTab = AppCore.lastTabMemory;
            AppCore.lastTabMemory = -1; // 只用于本次 recreate，用完即清
        } else if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt(STATE_TAB, TAB_LAN);
        } else {            int home = core.prefs.homePage();
            if (core.prefs.pageHidden().contains(home)) {
                home = TAB_LAN;
                for (int k : core.prefs.pageOrder()) {
                    if (!core.prefs.pageHidden().contains(k)) {
                        home = k;
                        break;
                    }
                }
            }
            currentTab = home;
        }
        // 相机权限弹窗期间被系统重建：这个标志只存字段的话会丢，
        // 回调里就会把「应答」当成「加入」去解析对方的确认码。
        if (savedInstanceState != null) {
            pendingScanAnswer = savedInstanceState.getBoolean(STATE_SCAN_ANSWER, false);
            // 被送去「所有文件访问」授权页时 Activity 重建了，也要记得回来继续开 WebDAV
            davPendingEnable = savedInstanceState.getBoolean(STATE_DAV_PENDING, false);
        }

        // 低版本没有 P2P：钳位必须放在 setupPager() 之前，否则 pager 已经按 P2P 下标
        // 记了 pendingPage，首帧布局后会先落到 P2P 页并弹「系统版本过低」，再被弹回首页。
        if (currentTab == TAB_P2P && Build.VERSION.SDK_INT < Const.MIN_P2P_API) currentTab = TAB_LAN;

        setupLanPage();
        setupP2pPage();
        setupSettingsPage();
        setupToolsPage();
        // 首屏内容先藏到下方，等第一次落定再依次浮起（避免首帧闪完整页面）
        Motion.preparePage(pageOf(currentTab));
        setupPager();
        pageRow.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (settledPage >= 0 || isFinishing() || isDestroyed()) return;
                // 极端情况（分页容器没触发 pending 落定）也必须把页面放出来
                firstPageRevealPending = false;
                Motion.revealPage(pageOf(currentTab));
            }
        }, 220L);

        if (core.prefs.clipSyncEnabled()) applyClipSync(true);
        ensureService();
        ensureLsDiscovery();
        lsTickHandler.postDelayed(lsTick, 15000);
        refresh();
        refreshSettings();
        refreshTools();
        // 把所有可点的卡片 / 按钮统一装上按压缩放（带 spring 回弹）
        Ui.pressAll(findViewById(R.id.main_root));
        // 底部导航单独处理：按下图标就放大，抬手立刻弹簧回弹，不再等页面落定后"Duang"一下
        setupNavPressFeedback();
        // 分享进来的文件必须等服务与发现流程起来再弹设备列表：
        // 原来在 ensureService 之前调用，冷启动时设备列表必然是空的，
        // 只会得到一句"附近还没有在线设备"，然后没有任何重发入口。
        pendingShareText = takeShareText();
        if (hasPendingShare() || pendingShareText != null) {
            pageRow.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    checkShareText();
                    checkShareInbox();
                }
            }, 2500);
        }

        if (AppCore.themeFadeIn) {
            AppCore.themeFadeIn = false;
            if (Motion.reduced(this)) {
                // 系统关了动画：新界面直接到位
            } else {
            final android.view.ViewGroup decor =
                    (android.view.ViewGroup) getWindow().getDecorView();
            final View veil = new View(this);
            veil.setBackgroundColor(getResources().getColor(R.color.bg));
            veil.setAlpha(1f);
            decor.addView(veil, new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            final Runnable remove = new Runnable() {
                @Override
                public void run() {
                    try {
                        decor.removeView(veil);
                    } catch (Throwable ignored) {
                    }
                }
            };
            veil.animate().alpha(0f).setDuration(320)
                    .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                    .withEndAction(remove).start();
            // 兜底：动画被打断时也必须移除遮罩，否则会一直盖着
            veil.postDelayed(remove, 900);
            }
        }
    }

    /**
     * 悬浮导航：胶囊抬离内容（elevation）+ 内容底部避让。
     * 页面是全屏铺的，导航叠在上面，所以必须给滚动容器留出被遮住的高度，
     * 否则最后一条永远滚不出来。
     */
    /**
     * 把手机当前剪贴板推给网页端（电脑上直接粘贴）。
     * 只在用户主动点击时读剪贴板——不做后台读取，也不给网页任何读取入口。
     */
    private void sendClipboardToWeb() {
        String text = null;
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                android.content.ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence cs = clip.getItemAt(0).coerceToText(this);
                    if (cs != null) text = cs.toString().trim();
                }
            }
        } catch (Throwable ignored) {
        }
        if (text == null || text.length() == 0) {
            Ui.toast(this, "剪贴板是空的");
            return;
        }
        if (text.length() > 8000) text = text.substring(0, 8000);
        try {
            com.jiuyue.lanmesh.model.ChatMessage m = new com.jiuyue.lanmesh.model.ChatMessage();
            m.peerDeviceId = "web-sync"; // 聚合进所有网页访客的会话，网页端 2.5 秒轮询能看到
            m.direction = com.jiuyue.lanmesh.model.ChatMessage.DIR_OUT;
            m.type = com.jiuyue.lanmesh.model.ChatMessage.TYPE_TEXT;
            m.text = text;
            m.status = com.jiuyue.lanmesh.model.ChatMessage.ST_SENT;
            core.messages.append(m);
            Ui.toast(this, "已发到网页端");
            refresh();
        } catch (Throwable t) {
            Ui.toast(this, "发送失败");
        }
    }

    private void setupFloatingNav() {
        final android.view.View seg = findViewById(R.id.seg_wrap);
        final android.view.View nav = findViewById(R.id.nav_container);
        if (seg == null || nav == null) return;

        // 不加 elevation：胶囊是半圆轮廓，系统阴影会在左右两个圆弧上堆成一坨，
        // 直边处又几乎没有，看起来像两只角挂着黑影。分离感交给 1dp 描边 + 下方淡出层。
        if (Build.VERSION.SDK_INT >= 21) {
            seg.setElevation(0f);
        }
        // 导航条入场：从下方 26dp 处浮上来 + 淡入，给首屏一个"浮起来"的开场
        if (!Motion.reduced(this)) {
            nav.setAlpha(0f);
            nav.setTranslationY(Ui.dp(this, 26));
            if (navScrim != null) navScrim.setAlpha(0f);
        }

        nav.post(new Runnable() {
            @Override
            public void run() {
                int used = seg.getHeight() + nav.getPaddingTop() + nav.getPaddingBottom();
                applyContentBottomInset(used + Ui.dp(MainActivity.this, 8));
                if (!Motion.reduced(MainActivity.this)) {
                    nav.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setStartDelay(120L)
                            .setDuration(420L)
                            .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                            .start();
                    if (navScrim != null) {
                        navScrim.animate().alpha(1f).setStartDelay(160L)
                                .setDuration(420L)
                                .setInterpolator(Motion.EMPHASIZED_DECELERATE).start();
                    }
                }
            }
        });
    }

    /**
     * 页面是全屏铺的，导航叠在上面。分两种情况：
     * - 局域网页是 LinearLayout，底部贴着「手动添加」按钮 → 抬页面根布局，列表不用留白；
     * - P2P / 设置页是 ScrollView → 留白加在滚动容器上，内容能从胶囊下面滚过去。
     */
    private void applyContentBottomInset(int px) {
        android.view.View lan = findViewById(R.id.page_lan);
        if (lan != null) {
            lan.setPadding(lan.getPaddingLeft(), lan.getPaddingTop(),
                    lan.getPaddingRight(), px);
        }
        // 工具页整页是 ScrollView，和 P2P/设置页一样把底部留白加在滚动容器上：
        // 卡片和记录一起滚，最后一条记录也能完整滚到悬浮导航上方
        int[] scrollPages = new int[]{R.id.page_p2p, R.id.page_settings, R.id.page_tools};
        for (int id : scrollPages) {
            android.view.View sv = findViewById(id);
            if (sv == null) continue;
            if (sv instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) sv).setClipToPadding(false);
            }
            sv.setPadding(sv.getPaddingLeft(), sv.getPaddingTop(),
                    sv.getPaddingRight(), px);
        }
    }

    private void bindViews() {
        tvEmpty = (TextView) findViewById(R.id.tv_empty);
        tvCount = (TextView) findViewById(R.id.tv_count);
        listView = (ListView) findViewById(R.id.list_peers);

        pager = (PanelPager) findViewById(R.id.panel_pager);
        segWrap = findViewById(R.id.seg_wrap);
        segSlider = (NavPill) findViewById(R.id.nav_slider);
        segTabs = findViewById(R.id.seg_tabs);
        navContainer = findViewById(R.id.nav_container);
        navScrim = findViewById(R.id.nav_scrim);

        navLan = findViewById(R.id.nav_lan);
        navP2p = findViewById(R.id.nav_p2p);
        navSettings = findViewById(R.id.nav_settings);
        navTools = findViewById(R.id.nav_tools);
        ivLan = (ImageView) findViewById(R.id.iv_nav_lan);
        ivP2p = (ImageView) findViewById(R.id.iv_nav_p2p);
        ivSettings = (ImageView) findViewById(R.id.iv_nav_settings);
        tvNavLan = (TextView) findViewById(R.id.tv_nav_lan);
        tvNavP2p = (TextView) findViewById(R.id.tv_nav_p2p);
        tvNavSettings = (TextView) findViewById(R.id.tv_nav_settings);

        btnP2pOffer = (TextView) findViewById(R.id.btn_p2p_offer);
        btnP2pJoin = (TextView) findViewById(R.id.btn_p2p_join);
        btnP2pAnswer = (TextView) findViewById(R.id.btn_p2p_answer);
        btnP2pClose = (TextView) findViewById(R.id.btn_p2p_close);
        tvP2pLog = (TextView) findViewById(R.id.tv_p2p_log);
        btnP2pClearLog = (TextView) findViewById(R.id.btn_p2p_clear_log);
        btnP2pShowCode = (TextView) findViewById(R.id.btn_p2p_show_code);
        btnP2pSend = (TextView) findViewById(R.id.btn_p2p_send);
        etP2pText = (android.widget.EditText) findViewById(R.id.et_p2p_text);
        p2pSendBar = findViewById(R.id.p2p_send_bar);
        tvP2pState = (TextView) findViewById(R.id.tv_p2p_state);
        tvP2pRetry = (TextView) findViewById(R.id.btn_p2p_retry);

        themeSeg = findViewById(R.id.seg_container);
        themeSlider = findViewById(R.id.theme_slider);
        segFollow = (TextView) findViewById(R.id.seg_follow);
        segLight = (TextView) findViewById(R.id.seg_light);
        segDark = (TextView) findViewById(R.id.seg_dark);
        tvSettingsNickname = (TextView) findViewById(R.id.tv_settings_nickname);
        tvShortId = (TextView) findViewById(R.id.tv_short_id);
        tvAddress = (TextView) findViewById(R.id.tv_address);
        tvAbout = (TextView) findViewById(R.id.tv_about);
        swAutoAccept = (com.jiuyue.lanmesh.ui.AnimSwitch) findViewById(R.id.sw_auto_accept);
        tvDownloadHint = (TextView) findViewById(R.id.tv_download_hint);
        tvSaveTree = (TextView) findViewById(R.id.tv_save_tree);
        pageP2p = findViewById(R.id.page_p2p);
        pageLan = findViewById(R.id.page_lan);
        pageSettings = findViewById(R.id.page_settings);
        pageTools = findViewById(R.id.page_tools);
        pageRow = findViewById(R.id.page_row);
        swLanMain = (com.jiuyue.lanmesh.ui.AnimSwitch) findViewById(R.id.sw_lan_main);
        tvLanState = (TextView) findViewById(R.id.tv_lan_state);
        tvBatteryState = (TextView) findViewById(R.id.tv_battery_state);
    }

    // ---------------- 局域网页 ----------------

    private void setupLanPage() {
        adapter = new PeerAdapter(this);
        adapter.setListener(new PeerAdapter.Listener() {
            @Override
            public void onPeerClick(Peer p) {
                if (p == null) return;
                Intent i = new Intent(MainActivity.this, ChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER_ID, p.deviceId);
                openChat(i);
            }

            @Override
            public void onPeerLongClick(Peer p) {
                if (p != null) showPeerInfo(p);
            }
        });
        listView.setAdapter(adapter);
        listView.setEmptyView(tvEmpty);
        Ui.pressRowList(listView);

        findViewById(R.id.row_lan_main).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (swLanMain != null) swLanMain.toggle();
            }
        });
        if (swLanMain != null) {
            swLanMain.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                    if (updatingLanMain) return;
                    core.prefs.setLanEnabled(isChecked);
                    NetService s = core.service();
                    if (s != null) s.setLanEnabled(isChecked);
                    updateLanState();
                    refresh();
                    Ui.toast(MainActivity.this, isChecked ? "局域网传输已开启" : "局域网传输已关闭");
                }
            });
        }
        findViewById(R.id.btn_manual).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                manualMenu();
            }
        });
        Ui.pressable(findViewById(R.id.btn_manual));

        final TextView btnRefresh = (TextView) findViewById(R.id.btn_refresh_peers);
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 不清空内存表：已连接/正在聊天的设备会从列表消失，聊天入口也没了。
                // 让发现结果自己刷新，过期的由 removeExpired 统一收敛。
                NetService s = core.service();
                if (s != null) s.restartDiscovery();
                refresh();
                android.util.Log.i("LanMeshUI", "refresh peers clicked");
                btnRefresh.setText("搜索中");
                btnRefresh.setBackgroundResource(R.drawable.bg_btn_primary);
                btnRefresh.setTextColor(getResources().getColor(R.color.on_accent));
                btnRefresh.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        btnRefresh.setText("重新搜索");
                        btnRefresh.setBackgroundResource(R.drawable.bg_btn_ghost);
                        btnRefresh.setTextColor(getResources().getColor(R.color.text));
                    }
                }, 1600);
                Ui.toast(MainActivity.this, "正在重新搜索附近设备…");
            }
        });
        Ui.pressable(btnRefresh);

        android.view.View toTools = findViewById(R.id.btn_lan_to_tools);
        if (toTools != null) {
            toTools.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTab(TAB_TOOLS);
                }
            });
            Ui.pressable(toTools);
        }

        // 横幅上的「不再显示」：点完就收起，列表吃掉这块空间，「手动添加」自然落到最底
        android.view.View bannerClose = findViewById(R.id.btn_lan_banner_close);
        if (bannerClose != null) {
            bannerClose.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    core.prefs.setHideWebBanner(true);
                    applyWebBanner(true);
                    Ui.toast(MainActivity.this, "已隐藏（可在 设置 → 其它 里恢复）");
                }
            });
            Ui.pressable(bannerClose);
        }
        applyWebBanner(false);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                final String stackKey = adapter.stackKeyAt(position);
                if (stackKey != null) {
                    // 展开/收起都由适配器在同一个列表项内部做高度动画，不再增删列表行
                    adapter.toggleStack(position, view);
                    return;
                }
                Peer p = adapter.getPeerAt(position);
                if (p == null) return;
                Intent i = new Intent(MainActivity.this, ChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER_ID, p.deviceId);
                openChat(i);
            }
        });
        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                // 堆叠行没有单独的「设备信息」可看；吃掉长按，避免松手时被当成点击展开
                if (adapter.isStack(position)) return true;
                Peer p = adapter.getPeerAt(position);
                if (p != null) showPeerInfo(p);
                return true;
            }
        });
    }

    /**
     * 设备页底部「去工具页用网页版」的横幅：用户点过「不再显示」就收起。
     * 点击隐藏时用高度 + alpha 一起收起，列表吃进空间，「手动添加」平滑落到最底；
     * 设置里恢复时则从上方滑出来。
     */
    private void applyWebBanner(boolean animate) {
        final android.view.View banner = findViewById(R.id.lan_tools_banner);
        if (banner == null) return;
        if (bannerAnim != null) {
            bannerAnim.cancel();
            bannerAnim = null;
        }
        final boolean show = !core.prefs.hideWebBanner();
        final android.view.View parent = (android.view.View) banner.getParent();
        final android.view.ViewGroup.LayoutParams lp = banner.getLayoutParams();
        final boolean nowVisible = banner.getVisibility() == View.VISIBLE;
        final boolean calm = Motion.reduced(this);
        if (!animate || calm || nowVisible == show || lp == null || parent == null) {
            banner.animate().cancel();
            banner.setVisibility(show ? View.VISIBLE : View.GONE);
            banner.setAlpha(1f);
            banner.setTranslationY(0f);
            if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                banner.setLayoutParams(lp);
            }
            return;
        }
        if (show) {
            banner.setVisibility(View.VISIBLE);
            banner.measure(android.view.View.MeasureSpec.makeMeasureSpec(parent.getWidth(),
                            android.view.View.MeasureSpec.AT_MOST),
                    android.view.View.MeasureSpec.makeMeasureSpec(0,
                            android.view.View.MeasureSpec.UNSPECIFIED));
            final int fullH = banner.getMeasuredHeight();
            lp.height = 0;
            banner.setLayoutParams(lp);
            banner.setAlpha(0f);
            android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f);
            bannerAnim = a;
            a.setDuration(280L);
            a.setInterpolator(Motion.EMPHASIZED_DECELERATE);
            a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(android.animation.ValueAnimator anim) {
                    float f = (Float) anim.getAnimatedValue();
                    lp.height = (int) (fullH * f);
                    banner.setLayoutParams(lp);
                    banner.setAlpha(Math.min(1f, f * 1.4f));
                    banner.setTranslationY(Ui.dp(MainActivity.this, 8f) * (1f - f));
                }
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator anim) {
                    bannerAnim = null;
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    banner.setLayoutParams(lp);
                    banner.setAlpha(1f);
                    banner.setTranslationY(0f);
                }
            });
            a.start();
        } else {
            final int fullH = banner.getHeight();
            android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f);
            bannerAnim = a;
            a.setDuration(200L);
            a.setInterpolator(Motion.EMPHASIZED_ACCELERATE);
            a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(android.animation.ValueAnimator anim) {
                    float f = (Float) anim.getAnimatedValue();
                    lp.height = (int) (fullH * (1f - f));
                    banner.setLayoutParams(lp);
                    banner.setAlpha(1f - f);
                }
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator anim) {
                    bannerAnim = null;
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    banner.setLayoutParams(lp);
                    banner.setVisibility(View.GONE);
                    banner.setAlpha(1f);
                }
            });
            a.start();
        }
    }

    // ---------------- P2P 页 ----------------

    private void setupP2pPage() {
        tvP2pRetry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                p2pProbed = false;
                runP2pProbe();
            }
        });
        btnP2pOffer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!P2pGate.versionAllowed(MainActivity.this)) return;
                P2pManager.get(MainActivity.this).startOffer();
            }
        });
        btnP2pJoin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!P2pGate.versionAllowed(MainActivity.this)) return;
                showScanChoice(false);
            }
        });
        btnP2pAnswer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showScanChoice(true);
            }
        });
        btnP2pClearLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                P2pManager.get(MainActivity.this).clearLogs();
                tvP2pLog.setText("尚未连接");
            }
        });
        btnP2pShowCode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                P2pManager mgr = P2pManager.get(MainActivity.this);
                if (mgr.localCode() == null || mgr.localCode().length() == 0) {
                    Ui.toast(MainActivity.this, "当前没有可用的二维码");
                    return;
                }
                boolean isAnswer = P2pManager.ST_ANSWER_READY.equals(mgr.state());
                showSignalDialog(isAnswer ? "确认码" : "连接码",
                        isAnswer ? "把这个码回给对方，等它连上" : "让对方扫上面的二维码，或把这个码发给对方", mgr.localCode());
            }
        });
        findViewById(R.id.btn_p2p_file).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!P2pManager.get(MainActivity.this).isConnected()) {
                    Ui.toast(MainActivity.this, "还没连上，先点「我来发起」或「我来加入」");
                    return;
                }
                Ui.sheet(MainActivity.this, new String[]{
                        "选择文件（可多选）",
                        "发送文件夹（自动打包）"
                }, new Ui.OnClick[]{
                        new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                pickP2pFiles();
                            }
                        },
                        new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                pickP2pDir();
                            }
                        }
                });
            }
        });
        btnP2pSend.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String text = etP2pText.getText().toString().trim();
                if (text.length() == 0) return;
                if (P2pManager.get(MainActivity.this).sendText(text)) {
                    etP2pText.setText("");
                }
            }
        });
        btnP2pClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                P2pManager.get(MainActivity.this).close();
                tvP2pLog.setText("尚未连接");
            }
        });
        Ui.pressable(tvP2pRetry);
        updateP2pHint();
    }

    // ---------------- P2P 发送文件 / 文件夹 ----------------

    /** P2P 文件选择：ACTION_OPEN_DOCUMENT + EXTRA_ALLOW_MULTIPLE，可一次选多个。 */
    private void pickP2pFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(Intent.createChooser(i, "选择要发送的文件（可多选）"), REQ_P2P_FILE);
        } catch (Throwable t) {
            Ui.toast(this, "没有可用的文件选择器");
        }
    }

    /** 文件夹走打包：接收端拿到的还是普通文件，老版本对端也能收。 */
    private void pickP2pDir() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(Intent.createChooser(i, "选择要发送的文件夹"), REQ_P2P_DIR);
        } catch (Throwable t) {
            Ui.toast(this, "这个系统没有文件夹选择器");
        }
    }

    /** 多选结果在 ClipData 里；单选（或不支持多选的选择器）只有 getData()。 */
    private java.util.ArrayList<android.net.Uri> pickedUris(Intent data) {
        java.util.ArrayList<android.net.Uri> out = new java.util.ArrayList<android.net.Uri>();
        if (data == null) return out;
        android.content.ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                android.content.ClipData.Item it = clip.getItemAt(i);
                if (it != null && it.getUri() != null) out.add(it.getUri());
            }
        } else if (data.getData() != null) {
            out.add(data.getData());
        }
        return out;
    }

    /** 文件夹打包（后台线程）→ 打包完成当普通文件排队发送。 */
    private void packP2pDirAndSend(final android.net.Uri tree) {
        final String base = com.jiuyue.lanmesh.core.DirZip.rootName(this, tree);
        Ui.toast(this, "正在打包「" + base + "」…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.File tmp = new java.io.File(getCacheDir(), "dirpack");
                if (!tmp.exists()) tmp.mkdirs();
                java.io.File[] olds = tmp.listFiles();
                if (olds != null) {
                    long cutoff = System.currentTimeMillis() - 24L * 3600 * 1000;
                    for (java.io.File o : olds) {
                        try {
                            if (o.lastModified() < cutoff) o.delete();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                final java.io.File zip = new java.io.File(tmp,
                        base + "-" + System.currentTimeMillis() + ".zip");
                try {
                    com.jiuyue.lanmesh.core.DirZip.pack(MainActivity.this, tree, zip, null);
                } catch (Throwable t) {
                    try {
                        zip.delete();
                    } catch (Throwable ignored) {
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Ui.toast(MainActivity.this, "打包失败，换一个文件夹试试");
                        }
                    });
                    return;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (zip.length() <= 0) {
                            Ui.toast(MainActivity.this, "这个文件夹是空的（或没有可读文件）");
                            try {
                                zip.delete();
                            } catch (Throwable ignored) {
                            }
                            return;
                        }
                        Ui.toast(MainActivity.this, "打包完成 "
                                + com.jiuyue.lanmesh.core.Util.humanSize(zip.length()));
                        java.util.ArrayList<P2pManager.P2pFile> one =
                                new java.util.ArrayList<P2pManager.P2pFile>();
                        one.add(new P2pManager.P2pFile(android.net.Uri.fromFile(zip),
                                base + ".zip", zip.length()));
                        P2pManager.get(MainActivity.this).sendFiles(one);
                    }
                });
            }
        }, "lanmesh-p2p-dirpack").start();
    }

    private void updateP2pHint() {
        if (Build.VERSION.SDK_INT < Const.MIN_P2P_API) {
            tvP2pState.setVisibility(View.VISIBLE);
            tvP2pState.setText(getString(R.string.p2p_low_version_title) + "\n\n"
                    + getString(R.string.p2p_low_version_msg, Util.systemVersion()));
            tvP2pRetry.setVisibility(View.GONE);
        } else {
            // 能力探测通过之前不占位置；只有探测失败才显示提示
            tvP2pState.setVisibility(View.GONE);
            tvP2pRetry.setVisibility(View.GONE);
        }
    }

    private void runP2pProbe() {
        if (probing) return;
        p2pProbed = true;
        if (Build.VERSION.SDK_INT < Const.MIN_P2P_API) {
            // 理论上到不了这里（tab 点击已拦截），双保险
            updateP2pHint();
            return;
        }
        probing = true;
        tvP2pState.setVisibility(View.GONE);
        tvP2pRetry.setVisibility(View.GONE);
        P2pGate.probeAsync(MainActivity.this, new P2pGate.ProbeCallback() {
            @Override
            public void onResult(String failureReason) {
                probing = false;
                if (failureReason == null) {
                    tvP2pState.setVisibility(View.GONE);
                } else {
                    tvP2pState.setVisibility(View.VISIBLE);
                    tvP2pState.setText(getString(R.string.p2p_unsupported) + "\n\n"
                            + failureReason);
                    tvP2pRetry.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    // ---------------- 设置页 ----------------

    private void setupSettingsPage() {
        themeLabels = new TextView[]{segFollow, segLight, segDark};
        View.OnClickListener themeClick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int mode = v.getId() == R.id.seg_light ? 1 : v.getId() == R.id.seg_dark ? 2 : 0;
                applyTheme(mode);
            }
        };
        segFollow.setOnClickListener(themeClick);
        segLight.setOnClickListener(themeClick);
        segDark.setOnClickListener(themeClick);
        if (themeSeg != null) {
            themeSeg.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or_, int ob) {
                    layoutThemeSlider();
                }
            });
        }

        View.OnClickListener nick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                editNickname();
            }
        };
        findViewById(R.id.row_nickname).setOnClickListener(nick);
        Ui.pressable(findViewById(R.id.row_nickname));

        findViewById(R.id.row_show_banner).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.prefs.setHideWebBanner(false);
                applyWebBanner(true);
                refreshSettings();
                Ui.toast(MainActivity.this, "已恢复设备页的网页版入口");
            }
        });
        Ui.pressable(findViewById(R.id.row_show_banner));

        findViewById(R.id.row_clear_web).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.confirm(MainActivity.this, "清除全部聊天记录",
                        "将删除本机保存的所有会话（包括与设备的聊天记录）和网页上传的文件。此操作不可恢复。",
                        "全部清除", new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                runCleanTask("正在清除…", new java.util.concurrent.Callable<Integer>() {
                                    @Override
                                    public Integer call() {
                                        return com.jiuyue.lanmesh.net.WebShareServer
                                                .cleanupEverything(MainActivity.this);
                                    }
                                }, "已清除 %d 个会话");
                            }
                        },
                        getString(R.string.cancel), null);
            }
        });
        if (tvAbout != null) {
            tvAbout.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/hesanyue50-lang/link-mesh")));
                    } catch (Throwable t) {
                        Ui.toast(MainActivity.this, "没有可用的浏览器");
                    }
                }
            });
        }
        findViewById(R.id.btn_copy_diag).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagnostics();
            }
        });
        Ui.pressable(findViewById(R.id.btn_copy_diag));

        findViewById(R.id.row_nav_manager).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                NavManager.show(MainActivity.this, new Runnable() {
                    @Override
                    public void run() {
                        applyNavConfig();
                    }
                });
            }
        });
        findViewById(R.id.row_save_tree).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseSaveTree();
            }
        });
        swAutoClip = (com.jiuyue.lanmesh.ui.AnimSwitch) findViewById(R.id.sw_auto_clip);
        android.view.View rowAutoClip = findViewById(R.id.row_auto_clip);
        if (rowAutoClip != null && swAutoClip != null) {
            rowAutoClip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean on = !core.prefs.autoClipFromWeb();
                    core.prefs.setAutoClipFromWeb(on);
                    updatingAutoClip = true;
                    swAutoClip.setChecked(on);
                    updatingAutoClip = false;
                    Ui.toast(MainActivity.this, on
                            ? "网页消息会自动复制到剪贴板"
                            : "已关闭：网页消息不再改剪贴板");
                }
            });
        }
        // AnimSwitch 构造函数里会 setClickable(true)，所以点开关本体也能翻转——
        // 但这两个开关原来没挂 OnCheckedChangeListener，点了只改视觉、不写 prefs。
        if (swAutoClip != null) {
            swAutoClip.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    if (updatingAutoClip) return;
                    core.prefs.setAutoClipFromWeb(checked);
                    Ui.toast(MainActivity.this, checked
                            ? "网页消息会自动复制到剪贴板"
                            : "已关闭：网页消息不再改剪贴板");
                }
            });
        }
        swEnc = (com.jiuyue.lanmesh.ui.AnimSwitch) findViewById(R.id.sw_enc);
        tvEncPass = (TextView) findViewById(R.id.tv_enc_pass);
        android.view.View rowEnc = findViewById(R.id.row_enc);
        if (rowEnc != null && swEnc != null) {
            rowEnc.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleEncryption();
                }
            });
        }
        if (swEnc != null) {
            swEnc.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    if (updatingEnc) return;
                    if (checked == core.prefs.encEnabled()) return;
                    toggleEncryption();
                    // toggleEncryption 可能弹确认框或跳去设口令：先把开关对齐回真实状态，
                    // 等用户确认后再由 updateDownloadSettings() 把它拨正
                    updatingEnc = true;
                    swEnc.setChecked(core.prefs.encEnabled());
                    updatingEnc = false;
                }
            });
        }
        android.view.View rowEncPass = findViewById(R.id.row_enc_pass);
        if (rowEncPass != null) {
            rowEncPass.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    editEncPass();
                }
            });
        }

        findViewById(R.id.row_auto_accept).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (swAutoAccept != null) swAutoAccept.toggle();
            }
        });
        if (swAutoAccept != null) {
            swAutoAccept.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                    if (updatingAutoAccept) return;
                    core.prefs.setAutoAcceptFiles(isChecked);
                    Ui.toast(MainActivity.this, isChecked
                            ? "已开启自动接收" : "已关闭自动接收，收到文件需手动确认");
                }
            });
        }
        findViewById(R.id.row_clean_transfers).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.confirm(MainActivity.this, "清理传输文件",
                        "将删除下载目录里的所有已接收文件（不影响聊天记录）。此操作不可恢复。",
                        "清理", new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                runCleanTask("正在清理…", new java.util.concurrent.Callable<Integer>() {
                                    @Override
                                    public Integer call() {
                                        return cleanTransferFiles();
                                    }
                                }, "已删除 %d 个文件");
                            }
                        },
                        getString(R.string.cancel), null);
            }
        });
        findViewById(R.id.row_clear_download).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.confirm(MainActivity.this, "清空保存目录",
                        "将删除保存目录（含公共文件夹中已保存的副本）里的全部文件，不影响聊天记录。此操作不可恢复。",
                        "清空", new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                runCleanTask("正在清空…", new java.util.concurrent.Callable<Integer>() {
                                    @Override
                                    public Integer call() {
                                        return clearSavedDirFiles();
                                    }
                                }, "已删除 %d 个文件");
                            }
                        },
                        getString(R.string.cancel), null);
            }
        });
        findViewById(R.id.row_open_download).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openDownloadDir();
            }
        });
        findViewById(R.id.row_autostart_perm).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAutostartSettings();
            }
        });
        findViewById(R.id.row_battery_opt).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestIgnoreBattery();
            }
        });
        findViewById(R.id.row_app_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    Ui.toast(MainActivity.this, "无法打开应用设置");
                }
            }
        });
    }

    private void applyTheme(final int mode) {
        if (mode == core.prefs.themeMode() && !willRecreate(mode)) {
            animateThemeTo(mode, null);
            return;
        }
        core.prefs.setThemeMode(mode);
        if (!willRecreate(mode)) {
            // 目标明度与当前一致：不重建、不遮罩，但必须同步 delegate，
            // 否则"跟随系统 → 浅色"锁定后，系统入夜仍会变深色
            AppCompatDelegate.setDefaultNightMode(nightOf(mode));
            animateThemeTo(mode, null);
            return;
        }
        // 先让滑块走完，再触发 recreate，避免用户只看到"页面突然重开"
        animateThemeTo(mode, new Runnable() {
            @Override
            public void run() {
                applyNightMode(mode);
            }
        });
    }

    /**
     * 主题切换的过渡：
     * ① 旧界面 160ms 淡出（而不是瞬间硬切）；
     * ② 触发 recreate；
     * ③ 新 Activity 从 alpha=0 淡入 220ms。
     * 因为 recreate 无法做跨主题的逐属性动画，用两层 alpha 过渡是最稳的做法，
     * API 19 上同样有效。
     */
    /** 目标明度是否与当前不同（不同才需要 recreate + 遮罩）。 */
    private boolean willRecreate(int mode) {
        int nightMask = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        boolean nowNight = nightMask == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        boolean target;
        if (mode == 1) {
            target = false;
        } else if (mode == 2) {
            target = true;
        } else {
            int sys = getApplicationContext().getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            target = sys == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        }
        return target != nowNight;
    }

    private int nightOf(int mode) {
        return mode == 1 ? AppCompatDelegate.MODE_NIGHT_NO
                : mode == 2 ? AppCompatDelegate.MODE_NIGHT_YES
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
    }

    private void applyNightMode(final int mode) {
        final int night = nightOf(mode);
        if (Motion.reduced(this)) {
            // 系统关了动画：直接切主题，不盖遮罩、不等淡出
            AppCore.themeFadeIn = false;
            AppCompatDelegate.setDefaultNightMode(night);
            return;
        }
        final android.view.ViewGroup decor =
                (android.view.ViewGroup) getWindow().getDecorView();
        final View veil = new View(this);
        veil.setBackgroundColor(getResources().getColor(R.color.bg));
        veil.setAlpha(0f);
        veil.setClickable(true); // 拦截过渡期间的重复点击
        decor.addView(veil, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        final Runnable abort = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                // 极端情况没有触发重建：必须清掉遮罩与标记，否则界面会被盖住
                AppCore.themeFadeIn = false;
                try {
                    decor.removeView(veil);
                } catch (Throwable ignored) {
                }
            }
        };
        veil.animate().alpha(1f).setDuration(220)
                .setInterpolator(Motion.EMPHASIZED)
                .withEndAction(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                AppCore.themeFadeIn = true;
                AppCompatDelegate.setDefaultNightMode(night);
            }
        }).start();
        veil.postDelayed(abort, 1600);
    }

    private void layoutThemeSlider() {
        if (themeSeg == null || themeSlider == null) return;
        int inner = themeSeg.getWidth() - themeSeg.getPaddingLeft() - themeSeg.getPaddingRight();
        int h = themeSeg.getHeight() - themeSeg.getPaddingTop() - themeSeg.getPaddingBottom();
        if (inner <= 0 || h <= 0) return;
        int w = inner / 3;
        android.view.ViewGroup.LayoutParams lp = themeSlider.getLayoutParams();
        boolean need = false;
        if (w > 0 && lp.width != w) {
            lp.width = w;
            need = true;
        }
        if (lp.height != h) {
            lp.height = h;
            need = true;
        }
        if (need) themeSlider.setLayoutParams(lp);
        if (!themeSliderInited) {
            themeSliderInited = true;
            themeProgress = core.prefs.themeMode();
        }
        applyThemeProgress(themeProgress);
    }

    /** 与底部导航同一套：滑块位置 + 标签颜色插值，全部由进度 p 驱动。 */
    private void applyThemeProgress(float p) {
        if (themeSeg == null || themeSlider == null || themeLabels == null) return;
        int inner = themeSeg.getWidth() - themeSeg.getPaddingLeft() - themeSeg.getPaddingRight();
        if (inner <= 0) return;
        float step = inner / 3f;
        float tx = p * step;
        // 过冲时夹住，避免滑块被父容器裁出锯齿
        if (tx < 0) tx = 0;
        if (tx > step * 2) tx = step * 2;
        themeSlider.setTranslationX(tx);

        int on = getResources().getColor(R.color.on_accent);
        int off = getResources().getColor(R.color.text_dim);
        for (int i = 0; i < themeLabels.length; i++) {
            float t = Math.max(0f, 1f - Math.abs(p - i));
            themeLabels[i].setTextColor(blendColor(off, on, t));
            themeLabels[i].setTypeface(null, t > 0.5f ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    /**
     * 分段控件动画：SPRING_POP（约 +5% 过冲），到位后滑块与标签颜色一起停稳。
     * 用单一进度值同时驱动位移与颜色，和底部导航的手感保持一致。
     */
    private void animateThemeTo(final int target, final Runnable after) {
        if (themeSeg == null || themeSlider == null) {
            themeProgress = target;
            if (after != null) after.run();
            return;
        }
        if (themeAnim != null) themeAnim.cancel();
        if (Motion.reduced(this)) {
            themeProgress = target;
            applyThemeProgress(target);
            if (after != null) after.run();
            return;
        }
        themeAnim = android.animation.ValueAnimator.ofFloat(themeProgress, target);
        themeAnim.setDuration(Motion.SPRING_POP.settleMs());
        themeAnim.setInterpolator(Motion.SPRING_POP);
        themeAnim.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator a) {
                themeProgress = (Float) a.getAnimatedValue();
                applyThemeProgress(themeProgress);
            }
        });
        themeAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean cancelled = false;

            @Override
            public void onAnimationCancel(android.animation.Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                if (cancelled) return;
                themeProgress = target;
                applyThemeProgress(target);
                if (after != null) after.run();
            }
        });
        themeAnim.start();
    }

    private void updateThemeSegments() {
        layoutThemeSlider();
    }

    private void requestIgnoreBattery() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Ui.toast(this, "已经忽略电池优化");
                    updateBatteryState();
                    return;
                }
                Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else {
                Ui.toast(this, "当前系统版本无需单独设置");
            }
        } catch (Throwable t) {
            Ui.toast(this, "无法打开电池优化设置，请手动在系统设置中允许");
        }
    }

    /**
     * 各品牌的自启动/后台管理页面没有公开 API，只能按包名 + Activity 逐个尝试。
     * 顺序覆盖国内主流 ROM：小米 / 华为 / OPPO·realme·一加 / vivo·iQOO /
     * 三星 / 魅族 / 努比亚 / 联想，最后统一回退到系统应用详情页。
     */
    private static final String[][] AUTOSTART_PAGES = new String[][]{
            // 小米 / Redmi（MIUI / HyperOS）
            {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
            // 华为 / 荣耀（EMUI / HarmonyOS）
            {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
            {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
            {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
            // OPPO / realme / 一加（ColorOS / OxygenOS）
            {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
            {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
            {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
            {"com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"},
            {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
            // vivo / iQOO
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
            {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
            {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
            {"com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"},
            // 三星（One UI）
            {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
            {"com.samsung.android.lool", "com.samsung.android.sm.ui.ram.AutoRunActivity"},
            // 魅族（Flyme）
            {"com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"},
            {"com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC"},
            // 努比亚 / 中兴
            {"cn.nubia.security2", "cn.nubia.security2.activity.PermissionManageActivity"},
            // 联想 / Moto
            {"com.lenovo.security", "com.lenovo.security.purebackground.PureBackgroundActivity"},
            {"com.motorola.moto", "com.motorola.moto.notification.NotificationSettingsActivity"}
    };

    private void openAutostartSettings() {
        // 先按当前品牌过滤，命中就直接跳，避免在别的品牌的组件上空转
        String maker = (Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase());
        String brand = (Build.BRAND == null ? "" : Build.BRAND.toLowerCase());
        java.util.List<String[]> ordered = new java.util.ArrayList<String[]>();
        for (String[] t : AUTOSTART_PAGES) {
            String pkg = t[0].toLowerCase();
            boolean sameBrand = false;
            if (maker.contains("xiaomi") || brand.contains("redmi")) sameBrand = pkg.contains("miui");
            else if (maker.contains("huawei") || brand.contains("honor")) sameBrand = pkg.contains("huawei") || pkg.contains("hihonor");
            else if (maker.contains("oppo") || maker.contains("realme") || brand.contains("oneplus")) {
                sameBrand = pkg.contains("coloros") || pkg.contains("oppo") || pkg.contains("oneplus");
            } else if (maker.contains("vivo") || brand.contains("iqoo")) {
                sameBrand = pkg.contains("vivo") || pkg.contains("iqoo");
            } else if (maker.contains("samsung")) sameBrand = pkg.contains("samsung");
            else if (maker.contains("meizu")) sameBrand = pkg.contains("meizu");
            else if (maker.contains("nubia") || maker.contains("zte")) sameBrand = pkg.contains("nubia");
            else if (maker.contains("lenovo") || maker.contains("motorola")) sameBrand = pkg.contains("lenovo") || pkg.contains("motorola");
            if (sameBrand) ordered.add(t);
        }
        for (String[] t : AUTOSTART_PAGES) {
            if (!ordered.contains(t)) ordered.add(t);
        }
        for (String[] t : ordered) {
            try {
                Intent i = new Intent();
                i.setComponent(new android.content.ComponentName(t[0], t[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            Ui.toast(this, "请手动在系统设置中开启自启动");
        }
    }

    private void updateBatteryState() {
        if (tvBatteryState == null) return;
        if (Build.VERSION.SDK_INT < 23) {
            // API 19-22 没有「忽略电池优化」这个概念：原来固定显示红字「未允许」，
            // 而点进去又说「当前系统版本无需单独设置」。
            tvBatteryState.setText("无需设置");
            tvBatteryState.setTextColor(getResources().getColor(R.color.accent));
            return;
        }
        boolean ok = false;
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            ok = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
        }
        tvBatteryState.setText(ok ? "已允许" : "未允许");
        tvBatteryState.setTextColor(getResources().getColor(ok ? R.color.accent : R.color.warn));
    }

    private void chooseSaveTree() {
        Ui.sheet(this, new String[]{"选择系统文件夹", "使用应用专属目录"}, new Ui.OnClick[]{
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        try {
                            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                            startActivityForResult(i, REQ_TREE);
                        } catch (Throwable t) {
                            Ui.toast(MainActivity.this, "无法打开目录选择器");
                        }
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        core.prefs.setSaveTreeUri("");
                        updateDownloadSettings();
                        Ui.toast(MainActivity.this, "已恢复为应用专属目录");
                    }
                }
        });
    }

    /**
     * 清空「保存目录」。
     *
     * 公共 SAF 目录里只删"聊天记录引用到的那些副本"——用户可能把保存目录选成
     * Download 甚至存储根，整目录 listFiles+delete 会连别人的文件一起删
     *（DocumentFile.delete 对目录还是递归删除）。
     */
    private int clearSavedDirFiles() {
        int n = 0;
        String tree = core.prefs.saveTreeUri();
        if (tree != null && tree.length() > 0 && Build.VERSION.SDK_INT >= 21) {
            java.util.HashSet<String> ours = new java.util.HashSet<String>();
            try {
                for (String pid : core.messages.peerIds()) {
                    for (com.jiuyue.lanmesh.model.ChatMessage m : core.messages.load(pid)) {
                        if (m.localPath != null && m.localPath.startsWith("content://")) {
                            ours.add(m.localPath);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            for (String path : ours) {
                try {
                    if (getContentResolver().delete(android.net.Uri.parse(path), null, null) > 0) n++;
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            java.io.File dir = com.jiuyue.lanmesh.core.StorageUtil.downloadDir(this);
            java.io.File[] list = dir.listFiles();
            if (list != null) {
                for (java.io.File f : list) {
                    if (f.isFile() && f.delete()) n++;
                }
            }
        } catch (Throwable ignored) {
        }
        return n;
    }

    /** 删文件/清会话放到后台：文件多时主线程直接删会 ANR。 */
    private void runCleanTask(final String hint, final java.util.concurrent.Callable<Integer> task,
                              final String doneFmt) {
        Ui.toast(this, hint);
        new Thread(new Runnable() {
            @Override
            public void run() {
                int n = 0;
                try {
                    Integer r = task.call();
                    if (r != null) n = r;
                } catch (Throwable ignored) {
                }
                final int count = n;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Ui.toast(MainActivity.this,
                                count > 0 ? doneFmt.replace("%d", String.valueOf(count)) : "没有可清理的内容");
                        refresh();
                        refreshSettings();
                    }
                });
            }
        }, "lanmesh-clean").start();
    }

    private int cleanTransferFiles() {
        int n = 0;
        try {
            java.io.File dir = com.jiuyue.lanmesh.core.StorageUtil.downloadDir(this);
            java.io.File[] list = dir.listFiles();
            if (list != null) {
                for (java.io.File f : list) {
                    if (f.isFile() && !f.getName().startsWith(".")) {
                        if (f.delete()) n++;
                    } else if (f.isDirectory() && "web".equals(f.getName())) {
                        java.io.File[] subs = f.listFiles();
                        if (subs != null) {
                            for (java.io.File sub : subs) {
                                if (sub.isFile() && sub.delete()) n++;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return n;
    }

    private void openDownloadDir() {
        String tree = core.prefs.saveTreeUri();
        if (tree != null && tree.length() > 0 && Build.VERSION.SDK_INT >= 21) {
            try {
                android.net.Uri treeUri = android.net.Uri.parse(tree);
                String docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
                android.net.Uri docUri = android.provider.DocumentsContract
                        .buildDocumentUriUsingTree(treeUri, docId);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(docUri, "vnd.android.document/directory");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        java.io.File dir = com.jiuyue.lanmesh.core.StorageUtil.downloadDir(this);
        String abs = dir.getAbsolutePath();
        String prefix = "/storage/emulated/0/";
        if (abs.startsWith(prefix)) {
            try {
                android.net.Uri uri = android.provider.DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents",
                        "primary:" + abs.substring(prefix.length()));
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, "vnd.android.document/directory");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        Ui.toast(this, "无法打开文件管理器：" + abs);
    }

    // ---------------- 传输加密 ----------------

    private void toggleEncryption() {
        if (updatingEnc) return;
        final boolean want = !core.prefs.encEnabled();
        if (want) {
            String pass = core.prefs.encPass();
            if (pass == null || pass.trim().length() < 4) {
                Ui.toast(this, "先设置一个至少 4 位的口令");
                editEncPass();
                return;
            }
            Ui.confirm(this, "开启传输加密",
                    "两台设备必须填同一个口令，否则连不上。对方版本太旧会直接连不上，不会退回不加密。",
                    "开启", new Ui.OnClick() {
                        @Override
                        public void onClick() {
                            core.prefs.setEncEnabled(true);
                            updateDownloadSettings();
                            Ui.toast(MainActivity.this, "传输加密已开启");
                        }
                    },
                    "取消", null);
            return;
        }
        core.prefs.setEncEnabled(false);
        updateDownloadSettings();
        Ui.toast(this, "传输加密已关闭，之后的连接为明文");
    }

    private void editEncPass() {
        final String cur = core.prefs.encPass();
        Ui.input(this, "加密口令（至少 4 位）", "两台设备填一样的口令", cur == null ? "" : cur,
                new Ui.OnText() {
                    @Override
                    public void onText(String text) {
                        String v = text == null ? "" : text.trim();
                        if (v.length() == 0) {
                            core.prefs.setEncPass("");
                            core.prefs.setEncEnabled(false);
                            updateDownloadSettings();
                            Ui.toast(MainActivity.this, "口令已清空，加密关闭");
                            return;
                        }
                        if (v.length() < 4) {
                            Ui.toast(MainActivity.this, "口令至少 4 位");
                            return;
                        }
                        core.prefs.setEncPass(v);
                        updateDownloadSettings();
                        Ui.toast(MainActivity.this, "口令已保存，另一台设备也要填相同口令");
                    }
                });
    }

    private void updateEncryptionSettings() {
        if (swEnc != null) {
            updatingEnc = true;
            swEnc.setChecked(core.prefs.encEnabled());
            updatingEnc = false;
        }
        if (swAutoClip != null) {
            updatingAutoClip = true;
            swAutoClip.setChecked(core.prefs.autoClipFromWeb());
            updatingAutoClip = false;
        }
        if (tvEncPass != null) {
            String p = core.prefs.encPass();
            if (p == null || p.length() == 0) {
                tvEncPass.setText("未设置");
            } else {
                // 只显示位数，不显示口令本身，避免截图泄露
                tvEncPass.setText(p.length() + " 位");
            }
        }
    }

    private void updateDownloadSettings() {
        updateEncryptionSettings();
        if (swAutoAccept != null) {
            updatingAutoAccept = true;
            swAutoAccept.setChecked(core.prefs.autoAcceptFiles());
            updatingAutoAccept = false;
        }
        if (tvSaveTree != null) {
            String tree = core.prefs.saveTreeUri();
            if (tree == null || tree.length() == 0) {
                tvSaveTree.setText("应用专属");
                cachedTreeUriForName = "";
                cachedTreeName = null;
            } else if (tree.equals(cachedTreeUriForName) && cachedTreeName != null) {
                tvSaveTree.setText(cachedTreeName); // 同一个目录不重复跨进程查询
            } else {
                String name = "已选择";
                try {
                    androidx.documentfile.provider.DocumentFile d =
                            androidx.documentfile.provider.DocumentFile.fromTreeUri(this,
                                    android.net.Uri.parse(tree));
                    if (d != null && d.getName() != null) name = d.getName();
                } catch (Throwable ignored) {
                }
                cachedTreeUriForName = tree;
                cachedTreeName = name;
                tvSaveTree.setText(name);
            }
        }
        if (tvDownloadHint != null) {
            tvDownloadHint.setText(com.jiuyue.lanmesh.core.StorageUtil.publicDirAvailable(this)
                    ? "接收的文件会复制到上面选的文件夹，文件管理器里能直接看到。"
                    : "系统限制：这里只能存进 App 自己的文件夹。点上面可以选一个系统文件夹。");
        }
    }

    private void refreshSettings() {
        // 注意：这里不要再调用 updateThemeSegments()。
        // 每次切到设置页都按 prefs 重置滑块位置，会在页面滑动/布局变化时
        // 表现为"滑块抽搐"；滑块只由点击动画与首次初始化驱动。
        tvSettingsNickname.setText(core.prefs.nickname());
        tvShortId.setText(core.prefs.shortId());
        NetService s = core.service();
        int port = s == null ? 0 : s.getPort();
        NetService svcForPort = core.service();
        int webPort = svcForPort == null ? 0 : svcForPort.getWebPort();
        boolean webOn = svcForPort != null && svcForPort.isWebShareRunning();
        if (port <= 0) {
            // 局域网关掉时 getPort() 返回 0，别显示成 10.0.0.5:0
            tvAddress.setText((cachedIp == null ? "无 Wi-Fi" : cachedIp) + " · 局域网传输已关闭");
        } else {
            tvAddress.setText((cachedIp == null ? "无 Wi-Fi" : cachedIp) + ":" + port
                    + ((cachedIp == null || !webOn || webPort <= 0)
                    ? "" : " · 网页 " + cachedIp + ":" + webPort));
        }
        updateBatteryState();
        updateDownloadSettings();
        // 设备页的网页版横幅被「不再显示」藏起来之后，设置里才出现恢复入口
        boolean bannerHidden = core.prefs.hideWebBanner();
        android.view.View restoreBanner = findViewById(R.id.row_show_banner);
        if (restoreBanner != null) {
            restoreBanner.setVisibility(bannerHidden ? View.VISIBLE : View.GONE);
        }
        android.view.View divBanner = findViewById(R.id.div_show_banner);
        if (divBanner != null) {
            divBanner.setVisibility(bannerHidden ? View.VISIBLE : View.GONE);
        }
        tvAbout.setText("Link Mesh " + versionName() + "\n"
                + "github.com/hesanyue50-lang/link-mesh");
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "1.0";
        }
    }

    // ---------------- 底部导航 ----------------

    private void setupPager() {
        navLan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(TAB_LAN);
            }
        });
        navSettings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(TAB_SETTINGS);
            }
        });
        if (navTools != null) {
            navTools.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTab(TAB_TOOLS);
                }
            });
        }
        navP2p.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 门禁在点击时执行：版本不够就停在当前页，不改变用户所在位置
                if (!P2pGate.versionAllowed(MainActivity.this)) return;
                showTab(TAB_P2P);
            }
        });

        if (segWrap != null) {
            segWrap.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or_, int ob) {
                    layoutSlider();
                }
            });
        }
        if (pager != null) {
            pager.setListener(new PanelPager.Listener() {
                @Override
                public void onPagerScroll(float progress) {
                    applyNavProgress(progress);
                }

                @Override
                public void onPageSettled(int page) {
                    // 必须显式限定外部类：匿名类自身也有同名方法，
                    // 直接写 onPageSettled(page) 会无限递归（曾导致一打开就闪退）
                    MainActivity.this.onPageSettled(page);
                }
            });
            // 关键顺序：必须在 View 布局前就把目标页交给 PanelPager
            // （pageWidth==0 时它会记为 pendingPage）。放到 post 里会与
            // onSizeChanged 的 scrollTo(0) 竞争，表现为重建后跳回第一页。
            // currentTab 是 key（0=局域网 1=P2P 2=设置 3=工具），而 XML 里页面顺序是
            // 局域网/P2P/工具/设置 —— key 2 和 3 正好与索引相反。原来把 key 当索引传进去，
            // 转屏或冷启动后会停在错误的页。顺序必须先由 applyNavConfig 重建，再按索引定位。
            applyNavConfig(false);
        }
    }

    /**
     * 滑块尺寸 = 导航条内宽 / 3，高度 = 标签行高。
     *
     * 必须等布局完成后再量：滑块是无内容的 View，XML 里写 match_parent
     * 在 AT_MOST 约束下会撑到上限，把导航条顶变形。
     */
    private void layoutSlider() {
        if (segWrap == null || segSlider == null || segTabs == null) return;
        int inner = segWrap.getWidth() - segWrap.getPaddingLeft() - segWrap.getPaddingRight();
        int h = segTabs.getHeight();
        if (inner <= 0 || h <= 0) return;
        int n = visibleTabs();
        int w = inner / n;
        android.view.ViewGroup.LayoutParams lp = segSlider.getLayoutParams();
        boolean need = false;
        if (w > 0 && lp.width != w) {
            lp.width = w;
            need = true;
        }
        if (lp.height != h) {
            lp.height = h;
            need = true;
        }
        if (need) segSlider.setLayoutParams(lp);
        navStep = w;
        applyNavProgress(pageProgress());
    }

    private int visibleTabs() {
        if (segTabs == null) return 1;
        int n = 0;
        android.view.ViewGroup g = (android.view.ViewGroup) segTabs;
        for (int i = 0; i < g.getChildCount(); i++) {
            if (g.getChildAt(i).getVisibility() != View.GONE) n++;
        }
        return Math.max(1, n);
    }

    private int keyOfNav(View v) {
        if (v.getId() == R.id.nav_lan) return TAB_LAN;
        if (v.getId() == R.id.nav_p2p) return TAB_P2P;
        if (v.getId() == R.id.nav_tools) return TAB_TOOLS;
        return TAB_SETTINGS;
    }

    private int indexOfKey(int key) {
        if (segTabs == null) return 0;
        android.view.ViewGroup g = (android.view.ViewGroup) segTabs;
        int idx = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() == View.GONE) continue;
            if (keyOfNav(v) == key) return idx;
            idx++;
        }
        return 0;
    }

    private int keyOfIndex(int idx) {
        if (segTabs == null) return TAB_LAN;
        android.view.ViewGroup g = (android.view.ViewGroup) segTabs;
        int cur = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() == View.GONE) continue;
            if (cur == idx) return keyOfNav(v);
            cur++;
        }
        return TAB_LAN;
    }

    private View pageOf(int key) {
        if (key == TAB_LAN) return pageLan;
        if (key == TAB_P2P) return pageP2p;
        if (key == TAB_TOOLS) return pageTools;
        return pageSettings;
    }

    private View navOf(int key) {
        if (key == TAB_LAN) return navLan;
        if (key == TAB_P2P) return navP2p;
        if (key == TAB_TOOLS) return navTools;
        return navSettings;
    }

    /** 按「顺序 + 隐藏」重建页面容器和底部导航；滑块按可见数重新等分。 */
    private void applyNavConfig() {
        applyNavConfig(true);
    }

    private void applyNavConfig(boolean animate) {
        if (segTabs == null || pageRow == null) return;
        android.widget.LinearLayout row = (android.widget.LinearLayout) pageRow;
        android.widget.LinearLayout tabs = (android.widget.LinearLayout) segTabs;
        row.removeAllViews();
        tabs.removeAllViews();
        java.util.Set<Integer> hidden = core.prefs.pageHidden();
        for (int key : core.prefs.pageOrder()) {
            if (hidden.contains(key)) continue;
            row.addView(pageOf(key));
            tabs.addView(navOf(key));
        }
        if (pager != null) pager.setPage(indexOfKey(currentTab), false);
        layoutSlider(); // 先滚到目标页再算滑块，否则会先用旧偏移算一帧
        if (animate && segWrap != null) {
            segWrap.animate().cancel();
            segWrap.setAlpha(0.55f);
            segWrap.setTranslationY(Ui.dp(this, 6));
            segWrap.animate().alpha(1f).translationY(0f).setDuration(220)
                    .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                    .start();
        }
    }

    private void updateLanState() {
        if (swLanMain != null) {
            updatingLanMain = true;
            swLanMain.setChecked(core.prefs.lanEnabled());
            updatingLanMain = false;
        }
        if (tvLanState == null) return;
        boolean on = core.prefs.lanEnabled();
        NetService s = core.service();
        int port = s == null ? 0 : s.getPort();
        tvLanState.setText(on
                ? "已开启 · 同一 Wi-Fi 下的设备能看到你"
                : "已关闭 · 别人看不到你，你也收不到别人发来的");
    }

    private float pageProgress() {
        if (pager == null || pager.getWidth() == 0) return indexOfKey(currentTab);
        return pager.getScrollX() / (float) pager.getWidth();
    }

    /**
     * 导航条完全由滚动进度驱动：滑块位置线性跟随，标签颜色按距离插值。
     * 不播放动画器 —— 手指拖到哪滑块就在哪，比"松手再播一段动画"跟手。
     */
    private void applyNavProgress(float progress) {
        if (segWrap == null || segSlider == null || segTabs == null) return;
        int inner = segWrap.getWidth() - segWrap.getPaddingLeft() - segWrap.getPaddingRight();
        if (inner <= 0) return;
        int n = visibleTabs();
        float step = inner / (float) n;
        float max = step * (n - 1);
        float tx = progress * step;
        if (tx < 0) tx = 0;
        if (tx > max) tx = max;
        segSlider.setTranslationX(tx);
        // 液体胶囊：落在整页时静息（亮 0.22、不拉伸），滑到两页中间时被拉长 + 提亮。
        // 只动 scale/translation，布局零开销。
        boolean calm = Motion.reduced(this);
        float nearest = Math.round(progress);
        float mid = Math.min(0.5f, Math.abs(progress - nearest));
        float stretch = calm ? 0f : Math.min(1f, mid * 2f);
        segSlider.setScaleX(1f + 0.14f * stretch);
        segSlider.setScaleY(1f + 0.045f * stretch);
        segSlider.setLevel(0.22f + 0.55f * stretch);

        applyPageDepth(progress, calm);

        int on = getResources().getColor(R.color.accent);
        int off = getResources().getColor(R.color.text_dim);
        android.view.ViewGroup g = (android.view.ViewGroup) segTabs;
        int idx = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View tab = g.getChildAt(i);
            if (tab.getVisibility() == View.GONE) continue;
            float rawT = Math.max(0f, 1f - Math.abs(progress - idx));
            // 颜色/字重/图标着色量化到 0.1 并缓存：只有跨档位才重建 ColorFilter 与按需换字重；
            // 位置/缩放每帧照常更新（便宜，且保证跟手）
            int q = Math.round(rawT * 10f);
            float t = q / 10f;
            try {
                android.view.ViewGroup tg = (android.view.ViewGroup) tab;
                ImageView icon = (ImageView) tg.getChildAt(0);
                TextView label = (TextView) tg.getChildAt(1);
                // 选中图标随进度微微放大并上浮；按下时再叠加一个即时的按压放大（见 setupNavPressFeedback）
                float press = keyOfNav(tab) == navPressKey ? navPressBoost : 0f;
                icon.setScaleX(1f + 0.16f * rawT + press);
                icon.setScaleY(1f + 0.16f * rawT + press);
                icon.setTranslationY(-Ui.dp(this, 2f) * rawT);
                Object tintTag = tab.getTag(R.id.tag_nav_tint);
                if (tintTag == null || !tintTag.equals(Integer.valueOf(q))) {
                    tab.setTag(R.id.tag_nav_tint, Integer.valueOf(q));
                    int c = blendColor(off, on, t);
                    icon.setAlpha(0.72f + 0.28f * t);
                    label.setTextColor(c);
                    icon.setColorFilter(c);
                    boolean wantBold = t > 0.5f;
                    Boolean bold = (Boolean) label.getTag();
                    if (bold == null || bold.booleanValue() != wantBold) {
                        label.setTypeface(null, wantBold
                                ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
                        label.setTag(Boolean.valueOf(wantBold));
                    }
                }
            } catch (Throwable ignored) {
            }
            idx++;
        }
    }

    /**
     * 分页深度：离中心越远的页越往后退（缩小 + 下沉），滑到中心时回到 1。
     * 只动页根的 scale/translationY（合成属性），不压整页 alpha，滚动跟手、低端机也不掉帧。
     */
    private void applyPageDepth(float progress, boolean calm) {
        if (!(pageRow instanceof ViewGroup)) return;
        android.view.ViewGroup row = (android.view.ViewGroup) pageRow;
        int rise = Ui.dp(this, 10);
        for (int i = 0; i < row.getChildCount(); i++) {
            View page = row.getChildAt(i);
            if (calm) {
                page.setAlpha(1f);
                page.setScaleX(1f);
                page.setScaleY(1f);
                page.setTranslationY(0f);
                continue;
            }
            float off = Math.abs(progress - i);
            if (off > 1f) off = 1f;
            // 不整页压 alpha：API 19 上整页半透明会每帧走离屏层，拖到一半时两边内容也像发灰
            page.setAlpha(1f);
            float s = 1f - 0.055f * off;
            page.setScaleX(s);
            page.setScaleY(s);
            page.setTranslationY(rise * off);
        }
    }

    private static int blendColor(int from, int to, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = (int) (android.graphics.Color.alpha(from)
                + (android.graphics.Color.alpha(to) - android.graphics.Color.alpha(from)) * t);
        int r = (int) (android.graphics.Color.red(from)
                + (android.graphics.Color.red(to) - android.graphics.Color.red(from)) * t);
        int g = (int) (android.graphics.Color.green(from)
                + (android.graphics.Color.green(to) - android.graphics.Color.green(from)) * t);
        int b = (int) (android.graphics.Color.blue(from)
                + (android.graphics.Color.blue(to) - android.graphics.Color.blue(from)) * t);
        return android.graphics.Color.argb(a, r, g, b);
    }

    private void showTab(int tab) {
        if (tab == TAB_P2P && !P2pGate.versionAllowed(this)) return;
        int targetIndex = indexOfKey(tab);
        if (tab == currentTab) {
            // 已经在这一页 / 正在去这一页：不重新触发目标页的入场（避免半路重播导致闪一下）
            return;
        }
        core.prefs.setLastTab(tab);
        AppCore.lastTabMemory = tab;
        currentTab = tab;
        if (tab == TAB_TOOLS) refreshTools();
        if (pager != null) {
            View target = pageOf(tab);
            if (target != null && !Motion.reduced(this)) {
                // 目标页一边滑进来，内容一边自下而上依次浮起；与 Pager 滑动的 340ms 重叠
                Motion.revealPageQuick(target);
            }
            pager.setPage(targetIndex, true);
        } else {
            currentTab = tab;
        }
    }

    /**
     * 底部导航按压反馈：手指按下的同一刻图标放大，抬手用弹簧回弹。
     * 放大由 applyNavProgress 统一写（选中态的 1.16 倍 + 按下的额外比例），
     * 这样页面滑动时选中放大和按压回弹不会互相覆盖。
     */
    private void setupNavPressFeedback() {
        View[] tabs = new View[]{navLan, navP2p, navTools, navSettings};
        for (final View tab : tabs) {
            if (tab == null) continue;
            tab.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, android.view.MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case android.view.MotionEvent.ACTION_DOWN:
                            navPressKey = keyOfNav(tab);
                            animateNavPress(0.12f, false);
                            break;
                        case android.view.MotionEvent.ACTION_UP:
                        case android.view.MotionEvent.ACTION_CANCEL:
                            if (navPressKey == keyOfNav(tab)) {
                                animateNavPress(0f, true);
                            }
                            break;
                        default:
                            break;
                    }
                    return false;
                }
            });
        }
    }

    /** 按下的放大要跟手（90ms 快起）；松开用 SPRING_POP 回弹并轻微过冲。 */
    private void animateNavPress(final float target, boolean spring) {
        android.animation.ValueAnimator old = navPressAnim;
        navPressAnim = null;
        if (old != null) {
            try { old.cancel(); } catch (Throwable ignored) {}
        }
        if (Motion.reduced(this)) {
            navPressBoost = target;
            applyNavProgress(pageProgress());
            return;
        }
        final android.animation.ValueAnimator a =
                android.animation.ValueAnimator.ofFloat(navPressBoost, target);
        a.setDuration(spring ? Motion.SPRING_POP.settleMs() : 90L);
        a.setInterpolator(spring ? Motion.SPRING_POP : Motion.EASE_OUT);
        a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator anim) {
                if (navPressAnim != a) return;
                navPressBoost = (Float) anim.getAnimatedValue();
                applyNavProgress(pageProgress());
            }
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (navPressAnim != a) return;
                navPressAnim = null;
                navPressBoost = target;
                applyNavProgress(pageProgress());
            }
        });
        navPressAnim = a;
        a.start();
    }

    /** 某页停稳后：触发该页的数据刷新与 P2P 探测。 */
    private void onPageSettled(int page) {
        int key = keyOfIndex(page);
        boolean firstSettle = settledPage < 0;
        settledPage = page;
        currentTab = key;
        core.prefs.setLastTab(key);
        AppCore.lastTabMemory = key;
        if (firstSettle && firstPageRevealPending) {
            // 首次进场：整页内容依次浮起（preparePage 在布局前已经把子项藏好了）
            firstPageRevealPending = false;
            Motion.revealPage(pageOf(key));
        }
        if (key == TAB_P2P) {
            if (Build.VERSION.SDK_INT < Const.MIN_P2P_API) {
                // 滑动也能到 P2P 页：同样拦截并回退，绝不隐藏入口。
                // 注意 setPage 的入参是"索引"不是 key：用户隐藏/重排后索引 0 可能正是 P2P，
                // 直接 setPage(TAB_LAN) 会同步递归到 StackOverflow
                P2pGate.versionAllowed(this);
                int fallback = keyOfIndex(0);
                if (fallback == TAB_P2P) fallback = TAB_SETTINGS;
                currentTab = fallback;
                AppCore.lastTabMemory = fallback;
                if (pager != null) {
                    int idx = indexOfKey(fallback);
                    if (pager.getPage() != idx) pager.setPage(idx, true);
                }
                return;
            }
            if (!p2pProbed) runP2pProbe();
        } else if (key == TAB_SETTINGS) {
            refreshSettings();
        } else if (key == TAB_TOOLS) {
            // 工具页是滑动也能到的，只在点导航项时刷新会让记录一直是旧的
            refreshTools();
        } else {
            refresh();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_TAB, currentTab);
        outState.putBoolean(STATE_SCAN_ANSWER, pendingScanAnswer);
        outState.putBoolean(STATE_DAV_PENDING, davPendingEnable);
    }

    // ---------------- 生命周期 ----------------

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            layoutSlider();
            layoutThemeSlider();
            // Android 10+ 后台读不到剪贴板，回到前台补读一次
            if (core.prefs.clipSyncEnabled()) ClipSync.pollNow();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Bus.register(this);
        layoutSlider();
        ensureService();
        refresh();
        refreshSettings();
        refreshTools();
        // IP 只在 onCreate 取一次的话，先开后连 Wi-Fi / 换网段后地址永远是旧的
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String ip = Util.localIpv4(MainActivity.this);
                if (ip == null || ip.equals(cachedIp)) return;
                cachedIp = ip;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                        refreshSettings();
                    }
                });
            }
        }, "lanmesh-ip").start();
        // onPause 里移除了 lsTick，回前台不补投的话 LocalSend 发现就永久停摆
        lsTickHandler.removeCallbacks(lsTick);
        lsTickHandler.postDelayed(lsTick, 1000);
        refreshTools(); // 从系统设置页授权回来，提示文案要跟着变
        // 被送去「所有文件访问」授权页的 WebDAV 开启流程：回来看授权有没有给
        if (davPendingEnable) {
            davPendingEnable = false;
            if (needsAllFilesPermission()) {
                Ui.toast(this, "还没授予「所有文件访问」，WebDAV 没有开启");
            } else {
                askDavPassword(true);
            }
            refreshTools();
        }
        syncP2pUi();
        requestNotificationPermission();
        replayPendingFileRequests();
        replayPendingTrust();
    }

    @Override
    protected void onPause() {
        Bus.unregister(this);
        lsTickHandler.removeCallbacks(lsTick);
        dismissSignalDialog(); // 旋转/切后台：不让 Dialog 挂在已销毁的 Activity 上
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // 主题动画回调可能持有已销毁的 Activity：不取消会在死实例上叠遮罩
        if (themeAnim != null) {
            try { themeAnim.cancel(); } catch (Throwable ignored) {}
            themeAnim = null;
        }
        if (bannerAnim != null) {
            try { bannerAnim.cancel(); } catch (Throwable ignored) {}
            bannerAnim = null;
        }
        // ClipSync.listener 是静态字段，不主动停会一直持有这个已经销毁的 Activity，
        // 转屏后旧实例还在往信任设备推剪贴板
        if (isFinishing()) ClipSync.stop(this);
        super.onDestroy();
    }

    /** LocalSend 发现的监听：每次重建都新建一份绑到当前 Activity。 */
    private com.jiuyue.lanmesh.net.ls.LsDiscovery.Listener lsListener() {
        return new com.jiuyue.lanmesh.net.ls.LsDiscovery.Listener() {
            @Override
            public void onDevicesChanged() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        syncLsPeers();
                    }
                });
            }

            @Override
            public void onAnnounceWanted() {
                com.jiuyue.lanmesh.net.ls.LsDiscovery x = core.lsDiscovery();
                if (x != null) x.announce();
            }
        };
    }

    private com.jiuyue.lanmesh.net.ls.LsServer.Callback lsCallback() {
        return new com.jiuyue.lanmesh.net.ls.LsServer.Callback() {
            @Override
            public void onFileReceived(String alias, String remoteIp,
                                       String fileName, long size,
                                       java.io.File saved, String error) {
                handleLsIncoming(remoteIp, fileName, size, saved, error);
            }
        };
    }

    /** LocalSend 发现：加入 224.0.0.167:53317，把对端并进设备列表。 */
    private void ensureLsDiscovery() {
        com.jiuyue.lanmesh.net.ls.LsDiscovery cur = core.lsDiscovery();
        if (cur != null) {
            // 重建（转屏/切主题）后必须把监听换到当前实例上：原来的匿名 listener 捕的是
            // 旧 Activity，AppCore 单例一直持有它 → 旧实例泄漏；新界面收不到 onDevicesChanged；
            // handleLsIncoming 里 isDestroyed() 直接 return → 收到的文件静默丢失。
            cur.setListener(lsListener());
            startLsServer();
            syncLsPeers();
            return;
        }
        try {
            com.jiuyue.lanmesh.net.ls.LsDiscovery d =
                    new com.jiuyue.lanmesh.net.ls.LsDiscovery(this, lsListener());
            core.attachLsDiscovery(d);
            d.start();
            d.announce();
            startLsServer();
        } catch (Throwable t) {
            android.util.Log.w("LanMeshUI", "ls discovery failed", t);
        }
    }

    /** LocalSend 接收端：在 53317 上提供 v2 API，官方客户端可以直接传给我们。 */
    private void startLsServer() {
        com.jiuyue.lanmesh.net.ls.LsServer cur = core.lsServer();
        if (cur != null) {
            cur.setCallback(lsCallback());
            return;
        }
        try {
            com.jiuyue.lanmesh.net.ls.LsServer sv =
                    new com.jiuyue.lanmesh.net.ls.LsServer(this, lsCallback());
            core.attachLsServer(sv);
            sv.start();
        } catch (Throwable t) {
            android.util.Log.w("LanMeshUI", "ls server failed", t);
        }
    }

    private void handleLsIncoming(final String remoteIp, final String fileName, final long size,
                                  final java.io.File saved, final String error) {
        // LsServer 在自己的线程池里回调，这里直接动 View 会抛 CalledFromWrongThreadException，
        // 被下面的 catch 吞掉后连"写会话 + 提示"都跑不到 —— 现象是文件收到了但聊天里没有
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                handleLsIncomingUi(remoteIp, fileName, size, saved, error);
            }
        });
    }

    private void handleLsIncomingUi(final String remoteIp, final String fileName, final long size,
                                    final java.io.File saved, final String error) {
        try {
            if (error != null) {
                Bus.toast("LocalSend: " + error);
                return;
            }
            String pid = null;
            String peerName = "LocalSend 设备";
            com.jiuyue.lanmesh.net.ls.LsDiscovery d = core.lsDiscovery();
            if (d != null) {
                for (com.jiuyue.lanmesh.net.ls.LsDevice dev : d.snapshot()) {
                    if (dev.host != null && dev.host.equals(remoteIp)) {
                        pid = Peer.LS_PREFIX + dev.fingerprint;
                        peerName = dev.displayName();
                        break;
                    }
                }
            }
            // 历史先记：即使对端还没被我们发现，用户也应该在传输记录里看到这个文件
            if (saved != null) {
                History.Entry he = new History.Entry();
                he.peerName = peerName;
                he.peerId = pid;
                he.fileName = saved.getName();
                he.size = size > 0 ? size : saved.length();
                he.ts = System.currentTimeMillis();
                he.dir = History.DIR_RECV;
                he.ok = true;
                he.localPath = saved.getAbsolutePath();
                History.add(this, he);
                refreshTools();
            }
            if (pid == null || core.peers.get(pid) == null) {
                // 对方只发了文件但还没被我们发现：不硬造会话，否则聊天页会打开一个空壳
                Bus.toast("收到 " + fileName + (saved == null ? "" : "（" + saved.getParent() + "）"));
                return;
            }
            com.jiuyue.lanmesh.model.ChatMessage m = new com.jiuyue.lanmesh.model.ChatMessage();
            m.peerDeviceId = pid;
            m.direction = com.jiuyue.lanmesh.model.ChatMessage.DIR_IN;
            m.type = com.jiuyue.lanmesh.model.ChatMessage.TYPE_FILE;
            m.fileId = java.util.UUID.randomUUID().toString();
            m.fileName = fileName;
            m.fileSize = size;
            m.localPath = saved == null ? null : saved.getAbsolutePath();
            m.status = com.jiuyue.lanmesh.model.ChatMessage.ST_DONE;
            m.progress = 100;
            m.transferMode = "localsend";
            core.messages.append(m);
            // 聊天页靠 MESSAGE_NEW 追加消息（MessageStore.append 自己不发事件），
            // 不发的话：正在看这个设备的聊天页会一直看不到这条，退出重进才出现。
            Bus.post(Bus.MESSAGE_NEW, m);
            Bus.toast("收到 " + fileName + (saved == null ? "" : "  " + saved.getParent()));
            refresh();
        } catch (Throwable t) {
            android.util.Log.w("LanMeshUI", "ls incoming failed", t);
        }
    }

    private void syncLsPeers() {
        com.jiuyue.lanmesh.net.ls.LsDiscovery d = core.lsDiscovery();
        if (d == null) return;
        boolean changed = false;
        for (com.jiuyue.lanmesh.net.ls.LsDevice dev : d.snapshot()) {
            changed |= core.peers.upsert(Peer.LS_PREFIX + dev.fingerprint,
                    dev.displayName(), dev.host, dev.port, Peer.SRC_LOCALSEND);
        }
        if (changed) refresh();
    }

    private void ensureService() {
        if (core.service() == null) {
            try {
                // API 26+ 后台不允许 startService，必须走前台服务入口，否则抛异常被吞、服务静默不启动
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(new Intent(this, NetService.class));
                } else {
                    startService(new Intent(this, NetService.class));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void requestNotificationPermission() {
        if (notifAsked) return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifAsked = true;
            try {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATION);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isWebRunning() {
        NetService s = core.service();
        return s != null && s.isWebShareRunning();
    }

    /** 网页端开关（工具页那个 switch）：和原来首页的开关同一套语义。 */
    private void setWebShare(boolean enable) {
        if (!core.prefs.lanEnabled()) {
            Ui.toast(MainActivity.this, "请先开启局域网传输");
            refreshTools();
            return;
        }
        core.prefs.setWebShareEnabled(enable);
        NetService s = core.service();
        if (s != null) s.setWebShareEnabled(enable);
        refreshTools();
        refresh();
        if (enable && !isWebRunning()) {
            // 10 个端口全被占时 NetService 会把 pref 复位并且不抛异常：不能照样说"已开启"
            Ui.toast(MainActivity.this, "网页端启动失败：端口被占用了");
            return;
        }
        Ui.toast(MainActivity.this, enable ? "网页端已开启" : "网页端已关闭，中转文件已清理");
    }

    private void openWebPage() {
        String url = webUrl();
        if (url == null) {
            Ui.toast(this, "当前没有 Wi-Fi 地址");
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            startActivity(i);
        } catch (Throwable t) {
            Ui.toast(this, "没有可用的浏览器，地址已复制");
            copy(url);
        }
    }

    private String webUrl() {
        if (cachedIp == null) return null;
        NetService s = core.service();
        if (s == null || !s.isWebShareRunning()) return null; // 没在监听就别给死链
        int webPort = s.getWebPort();
        if (webPort <= 0) return null;
        return "http://" + cachedIp + ":" + webPort;
    }

    private void refresh() {
        List<Peer> peers = core.peers.list();
        adapter.setData(peers);
        long nowMs = System.currentTimeMillis();
        int online = 0;
        for (Peer p : peers) if (p.isOnline(nowMs)) online++;
        String countText = getString(R.string.nearby_count, online);
        if (!countText.equals(lastCountText)) {
            boolean first = lastCountText == null;
            lastCountText = countText;
            tvCount.setText(countText);
            // 在线数变化时轻弹一下，视线不用去盯数字也能察觉"有新设备了"
            if (!first) Motion.pulse(tvCount, 1.14f);
        }
        updateLanState();
    }

    // ---------------- 交互 ----------------

    private void editNickname() {
        editNickname(core.prefs.nickname());
    }

    /**
     * 改名。这个网络里已经有同名设备就不让用——否则两台的列表里都是同一个名字，
     * 谁是谁都分不清。
     */
    private void editNickname(final String initial) {
        Ui.input(this, getString(R.string.nickname_title), getString(R.string.nickname_hint),
                initial, new Ui.OnText() {
                    @Override
                    public void onText(String text) {
                        String name = text == null ? "" : text.trim();
                        if (name.length() == 0) return;
                        if (name.length() > 24) name = name.substring(0, 24); // 与 Prefs.setNickname 对齐
                        boolean unchanged = name.equalsIgnoreCase(core.prefs.nickname().trim());
                        if (!unchanged && nicknameTaken(name)) {
                            Ui.toast(MainActivity.this, "名字已被占用，请换一个");
                            editNickname(name);
                            return;
                        }
                        core.prefs.setNickname(name);
                        NetService s = core.service();
                        if (s != null) s.refreshDiscovery();
                        refresh();
                        refreshSettings();
                    }
                });
    }

    /**
     * 这个网络下（此刻在线、能看见的设备里）有没有叫这个名字的。
     * 只算在线设备：PeerRegistry 里的历史设备会一直留着（记得住、不清），
     * 拿它们来占名等于名字被一台早就没带来过的机器永久占死。
     */
    private boolean nicknameTaken(String name) {
        if (name == null) return false;
        String want = name.trim();
        if (want.length() == 0) return false;
        String selfId = core.prefs.deviceId();
        long now = System.currentTimeMillis();
        List<Peer> peers = core.peers.list();
        for (Peer p : peers) {
            if (p == null) continue;
            if (selfId != null && selfId.equals(p.deviceId)) continue;
            if (!p.isOnline(now)) continue;
            String n = p.nickname;
            if (n != null && n.trim().equalsIgnoreCase(want)) return true;
        }
        return false;
    }

    /** 一个按钮承载三种添加入口：输地址 / 扫对方 / 给对方扫。 */
    private void manualMenu() {
        String[] items = new String[]{"扫对方屏幕上的二维码", "让对方扫我的二维码", "手动输入地址"};
        Ui.sheet(this, "没看到对方？试试这几种办法", items, new Ui.OnClick[]{
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        launchLanScanner();
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        showMyQrCode();
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        manualAdd();
                    }
                }
        });
    }

    private void launchLanScanner() {
        try {
            com.google.zxing.integration.android.IntentIntegrator integrator =
                    new com.google.zxing.integration.android.IntentIntegrator(this);
            integrator.setDesiredBarcodeFormats(
                    com.google.zxing.integration.android.IntentIntegrator.QR_CODE);
            integrator.setPrompt("");
            integrator.setBeepEnabled(false);
            integrator.setOrientationLocked(false);
            integrator.setCaptureActivity(QrScanActivity.class);
            startActivityForResult(integrator.createScanIntent(), REQ_SCAN_LAN);
        } catch (Throwable t) {
            Ui.toast(this, "无法启动扫码: " + t.getMessage());
        }
    }

    /** 我的连接二维码：内容 lm1|deviceId|ip|port|昵称，对方扫完直接进聊天，不用等发现。 */
    private void showMyQrCode() {
        NetService svc = core.service();
        int port = svc == null ? 0 : svc.getPort();
        final String ip = cachedIp != null ? cachedIp : Util.localIpv4(this);
        if (port <= 0 || ip == null) {
            Ui.toast(this, "服务未启动，先打开局域网传输");
            return;
        }
        String payload = "lm1|" + core.prefs.deviceId() + "|" + ip + "|" + port
                + "|" + core.prefs.nickname();
        Ui.showQr(this, "让对方扫这个", ip + ":" + port, payload, "完成", null);
    }

    private void handleLanScan(String text) {
        if (text == null || !text.startsWith("lm1|")) {
            Ui.toast(this, "不是 Link Mesh 的连接码");
            return;
        }
        try {
            String[] p = text.split("\\|", 5);
            if (p.length < 4) throw new IllegalArgumentException("bad");
            String id = p[1];
            String host = p[2];
            int port = Integer.parseInt(p[3]);
            String nick = p.length > 4 ? p[4] : "";
            if (id.equals(core.prefs.deviceId())) {
                Ui.toast(this, "这是本机的二维码");
                return;
            }
            if (host == null || host.length() == 0 || port <= 0) throw new IllegalArgumentException("bad");
            // 端口上界也要校验（手动输入那条路有）：99999 的二维码会被永久写进设备表
            if (port > 65535) throw new IllegalArgumentException("bad");
            if (host.indexOf('/') >= 0 || host.indexOf(' ') >= 0 || host.indexOf('|') >= 0) {
                throw new IllegalArgumentException("bad");
            }
            core.peers.upsert(id, nick, host, port, Peer.SRC_MANUAL);
            refresh();
            Ui.toast(this, "已添加 " + (nick == null || nick.length() == 0 ? "设备" : nick));
        } catch (Throwable t) {
            Ui.toast(this, "二维码内容无法识别");
        }
    }

    private void manualAdd() {
        Ui.input(this, getString(R.string.manual_title), getString(R.string.manual_hint), "",
                new Ui.OnText() {
                    @Override
                    public void onText(String text) {
                        connectManual(text);
                    }
                });
    }

    private void connectManual(String text) {
        if (text == null) return;
        String v = text.trim();
        if (v.length() == 0) return;
        String host;
        int port = Const.DEFAULT_TCP_PORT;
        int idx = v.lastIndexOf(':');
        if (idx > 0) {
            host = v.substring(0, idx).trim();
            try {
                port = Integer.parseInt(v.substring(idx + 1).trim());
            } catch (Throwable t) {
                Ui.alert(this, getString(R.string.manual_title), getString(R.string.manual_invalid),
                        getString(R.string.know), null);
                return;
            }
        } else {
            host = v;
        }
        if (host.length() == 0 || port <= 0 || port > 65535) {
            Ui.alert(this, getString(R.string.manual_title), getString(R.string.manual_invalid),
                    getString(R.string.know), null);
            return;
        }
        NetService s = core.service();
        if (s == null) {
            Ui.alert(this, getString(R.string.manual_title), "网络服务尚未就绪，请稍后重试",
                    getString(R.string.know), null);
            return;
        }
        Ui.toast(this, getString(R.string.connecting_to, host + ":" + port));
        s.connectManual(host, port);
    }

    private void showPeerInfo(final Peer p) {
        String msg = p.displayName() + "\n设备编号：" + p.shortId()
                + "\n地址：" + p.address()
                + "\n来源：" + p.connLabel()
                + "\n状态：" + (p.isOnline(System.currentTimeMillis()) ? "在线" : "离线")
                + "\n信任：" + (p.trusted ? "已信任" : "未信任");
        Ui.confirm(this, "设备信息", msg,
                "复制地址", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        copy(p.address());
                    }
                },
                "从列表移除", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        core.peers.remove(p.deviceId);
                        refresh();
                    }
                });
    }

    private void copyDiagnostics() {
        NetService s = core.service();
        String info = "LanMesh 诊断\n"
                + "本机设备编号: " + core.prefs.shortId() + "\n"
                + "昵称: " + core.prefs.nickname() + "\n"
                + "系统: " + Util.systemVersion() + "\n"
                + "IP: " + Util.safe(cachedIp) + "\n"
                + "TCP端口: " + (s == null ? "未启动" : String.valueOf(s.getPort())) + "\n"
                + "MIN_P2P_API: " + Const.MIN_P2P_API + "\n"
                + "设备数: " + core.peers.list().size() + "\n"
                + "发现: NSD + UDP组播(5s降级) + 手动";
        copy(info);
    }

    private void copy(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                ClipSync.suppressOnce(this, text);
                cm.setPrimaryClip(ClipData.newPlainText("lanmesh", text));
                Ui.toast(this, "已复制");
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- Bus ----------------

    @Override
    public void onEvent(String type, Object payload) {
        if (Bus.PEERS_CHANGED.equals(type) || Bus.PEER_UPDATED.equals(type)) {
            refresh();
        } else if (Bus.TOAST.equals(type) && payload instanceof String) {
            Ui.toast(this, (String) payload);
        } else if (Bus.MANUAL_RESULT.equals(type) && payload instanceof String) {
            String r = (String) payload;
            if (r.startsWith("fail:")) {
                String err = r.substring(5);
                if (TextUtils.isEmpty(err)) err = "未知错误";
                Ui.confirm(this, getString(R.string.manual_title),
                        getString(R.string.connect_failed, err),
                        getString(R.string.retry), new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                manualAdd();
                            }
                        },
                        getString(R.string.know), null);
            }
        } else if (Bus.P2P_STATE.equals(type) && payload instanceof String) {
            onP2pState((String) payload);
        } else if (Bus.P2P_DETAIL.equals(type) && payload instanceof String) {
            tvP2pLog.append("\n" + payload);
        } else if (Bus.PORT_MAP.equals(type) && payload instanceof String) {
            String v = (String) payload;
            if (v.startsWith("fail:")) {
                tvP2pLog.append("\n端口映射: 不可用（" + v.substring(5) + "）");
            } else {
                tvP2pLog.append("\n端口映射: " + v);
            }
        } else if (Bus.P2P_LOG.equals(type) && payload instanceof String) {
            // 状态变化时 syncP2pUi 会整体重建，这里只处理纯日志（文本消息）
            // 为避免重复，仅在当前不是状态切换瞬间追加
            tvP2pLog.append("\n" + payload);
        } else if (Bus.P2P_TEXT.equals(type) && payload instanceof String) {
            // 文本消息已由 P2P_LOG 统一处理
        } else if (Bus.FILE_REQUEST.equals(type) && payload instanceof NetService.FileRequest) {
            enqueueFileRequest((NetService.FileRequest) payload);
        } else if (Bus.TRUST_REQUEST.equals(type) && payload instanceof NetService.TrustRequest) {
            enqueueTrust((NetService.TrustRequest) payload);
        }
    }

    private void showScanChoice(final boolean isAnswer) {
        Ui.sheet(this, new String[]{"扫对方的二维码", "粘贴连接码"}, new Ui.OnClick[]{
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        startQrScan(isAnswer);
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        promptSignalText(isAnswer);
                    }
                }
        });
    }

    private void promptSignalText(final boolean isAnswer) {
        Ui.input(this,
                isAnswer ? "粘贴对方的确认码" : "粘贴对方的连接码",
                isAnswer ? "粘贴对方发来的确认码" : "粘贴对方发来的连接码", "",
                new Ui.OnText() {
                    @Override
                    public void onText(String text) {
                        if (text == null || text.trim().length() == 0) return;
                        if (isAnswer) P2pManager.get(MainActivity.this).applyAnswer(text.trim());
                        else P2pManager.get(MainActivity.this).acceptOffer(text.trim());
                    }
                });
    }

    private void startQrScan(boolean isAnswer) {
        pendingScanAnswer = isAnswer;
        // API 23+ 扫码前要拿相机权限；库本身不负责申请
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        launchScanner(isAnswer);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchScanner(pendingScanAnswer);
            } else {
                Ui.toast(this, "未授予相机权限，可改用粘贴文本");
            }
        }
    }

    private void launchScanner(boolean isAnswer) {
        try {
            com.google.zxing.integration.android.IntentIntegrator integrator =
                    new com.google.zxing.integration.android.IntentIntegrator(this);
            integrator.setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.QR_CODE);
            integrator.setPrompt("");
            integrator.setBeepEnabled(false);
            integrator.setOrientationLocked(false);
            integrator.setCaptureActivity(QrScanActivity.class);
            // 库没有 initiateScan(requestCode) 重载：自己拿 Intent 再 startActivityForResult
            Intent scanIntent = integrator.createScanIntent();
            android.util.Log.i("LanMeshQr", "launch scan -> " + scanIntent.getComponent()
                    + " action=" + scanIntent.getAction());
            startActivityForResult(scanIntent,
                    isAnswer ? REQ_SCAN_ANSWER : REQ_SCAN_JOIN);
        } catch (Throwable t) {
            Ui.toast(this, "无法启动扫码: " + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        android.util.Log.i("LanMeshQr", "onActivityResult req=" + requestCode
                + " res=" + resultCode + " hasData=" + (data != null));
        if (requestCode == REQ_P2P_FILE) {
            if (resultCode != RESULT_OK) return;
            final java.util.ArrayList<P2pManager.P2pFile> list =
                    new java.util.ArrayList<P2pManager.P2pFile>();
            for (android.net.Uri uri : pickedUris(data)) {
                try {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
                String name = null;
                long size = 0;
                try {
                    androidx.documentfile.provider.DocumentFile doc =
                            androidx.documentfile.provider.DocumentFile.fromSingleUri(this, uri);
                    if (doc != null) {
                        name = doc.getName();
                        size = doc.length();
                    }
                } catch (Throwable ignored) {
                }
                if (name == null || name.length() == 0) name = "file-" + System.currentTimeMillis();
                if (size <= 0) {
                    // 一个文件读不到大小不该把整批都扔掉，单独提示后跳过
                    Ui.toast(this, "跳过读不到大小的文件：" + name);
                    continue;
                }
                list.add(new P2pManager.P2pFile(uri, name, size));
            }
            if (list.isEmpty()) return;
            P2pManager.get(this).sendFiles(list);
            return;
        }
        if (requestCode == REQ_P2P_DIR) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                packP2pDirAndSend(data.getData());
            }
            return;
        }
        if (requestCode == REQ_TREE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                android.net.Uri uri = data.getData();
                int flags = data.getFlags()
                        & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                if (flags == 0) {
                    flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                }
                try {
                    getContentResolver().takePersistableUriPermission(uri, flags);
                    android.util.Log.i("LanMeshQr", "tree permission taken: " + uri);
                } catch (Throwable t) {
                    android.util.Log.w("LanMeshQr", "takePersistableUriPermission failed", t);
                }
                core.prefs.setSaveTreeUri(uri.toString());
                updateDownloadSettings();
                Ui.toast(this, "保存目录已设置");
            } else {
                Ui.toast(this, "未选择目录");
            }
            return;
        }
        String scanned = null;
        if (data != null) {
            // 先手动读 ZXing 的标准 extra，避免库版本差异导致 parse 返回 null
            if (data.hasExtra("SCAN_RESULT")) {
                scanned = data.getStringExtra("SCAN_RESULT");
            }
            if (scanned == null) {
                com.google.zxing.integration.android.IntentResult r =
                        com.google.zxing.integration.android.IntentIntegrator
                                .parseActivityResult(requestCode, resultCode, data);
                if (r != null) scanned = r.getContents();
            }
        }
        if (scanned != null) {
            scanned = scanned.trim();
            android.util.Log.i("LanMeshQr", "scan ok len=" + scanned.length()
                    + " req=" + requestCode);
            if (requestCode == REQ_SCAN_JOIN) {
                P2pManager.get(this).acceptOffer(scanned);
                return;
            }
            if (requestCode == REQ_SCAN_ANSWER) {
                P2pManager.get(this).applyAnswer(scanned);
                return;
            }
            if (requestCode == REQ_SCAN_LAN) {
                handleLanScan(scanned);
                return;
            }
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private static String p2pStateTitle(String st) {
        if (P2pManager.ST_OFFER_READY.equals(st)) return "已生成连接二维码";
        if (P2pManager.ST_ANSWER_READY.equals(st)) return "已生成确认码";
        if (P2pManager.ST_CONNECTING.equals(st)) return "正在建立连接…";
        if (P2pManager.ST_CONNECTED.equals(st)) return "已连接，可以发消息和文件了";
        if (P2pManager.ST_FAILED.equals(st)) return "连接失败";
        return "还没连接";
    }

    /** 把 P2pManager 的状态/日志/按钮可见性一次性同步到 UI。 */
    private void syncP2pUi() {
        if (tvP2pState == null) return;
        P2pManager mgr = P2pManager.get(this);
        String st = mgr.state();
        StringBuilder sb = new StringBuilder();
        for (String l : mgr.logs()) sb.append(l).append('\n');
        tvP2pLog.setText(sb.length() == 0 ? "还没有连接" : sb.toString().trim());

        boolean idle = P2pManager.ST_IDLE.equals(st);
        if (idle) {
            showCollapsible(tvP2pState, false);
        } else {
            tvP2pState.setText(p2pStateTitle(st)
                    + (mgr.detail().length() > 0 ? "\n" + mgr.detail() : ""));
            showCollapsible(tvP2pState, true);
        }
        btnP2pClose.setVisibility(idle ? View.GONE : View.VISIBLE);
        // 连接日志只在失败时露出来：平时它是满屏看不懂的英文，会把人吓走
        android.view.View logSec = findViewById(R.id.p2p_log_section);
        if (logSec != null) {
            showCollapsible(logSec, P2pManager.ST_FAILED.equals(st));
        }

        boolean offerReady = P2pManager.ST_OFFER_READY.equals(st);
        boolean answerReady = P2pManager.ST_ANSWER_READY.equals(st);
        boolean connected = P2pManager.ST_CONNECTED.equals(st);
        boolean connecting = P2pManager.ST_CONNECTING.equals(st);

        btnP2pAnswer.setVisibility(offerReady ? View.VISIBLE : View.GONE);
        btnP2pShowCode.setVisibility(offerReady || answerReady ? View.VISIBLE : View.GONE);
        showCollapsible(p2pSendBar, connected);
        btnP2pOffer.setEnabled(!connecting);
        btnP2pJoin.setEnabled(!connecting);
        btnP2pOffer.setAlpha(connecting ? 0.5f : 1f);
        btnP2pJoin.setAlpha(connecting ? 0.5f : 1f);
    }

    private void onP2pState(String st) {
        P2pManager mgr = P2pManager.get(this);
        boolean onP2pPage = currentTab == TAB_P2P;
        if (P2pManager.ST_OFFER_READY.equals(st)) {
            btnP2pAnswer.setVisibility(View.VISIBLE);
            if (onP2pPage) {
                showSignalDialog("连接码", "让对方扫上面的二维码，或把这个码发给对方；对方回给你一个确认码，点「粘贴对方的确认码」填进来。",
                        mgr.localCode());
            } else {
                Ui.toast(this, "连接码已生成，去「远程」页查看");
            }
        } else if (P2pManager.ST_ANSWER_READY.equals(st)) {
            btnP2pAnswer.setVisibility(View.GONE);
            if (onP2pPage) {
                showSignalDialog("确认码", "把这个码回给对方，等它连上。", mgr.localCode());
            } else {
                Ui.toast(this, "确认码已生成，去「远程」页查看");
            }
        } else if (P2pManager.ST_CONNECTED.equals(st)) {
            btnP2pAnswer.setVisibility(View.GONE);
            Ui.toast(this, "连上了，可以发消息和文件了");
            tvP2pLog.append("\n已连接，可以发送文本");
        } else if (P2pManager.ST_FAILED.equals(st)) {
            btnP2pAnswer.setVisibility(View.GONE);
            if (!onP2pPage) {
                Ui.toast(this, "没连上：" + mgr.detail());
                syncP2pUi();
                return;
            }
            Ui.confirm(this, "没连上",
                    mgr.detail() + "\n\n可以改用同一个 Wi-Fi 下的「附近设备」，或者让对方用浏览器打开你的网页版。",
                    "去附近设备", new Ui.OnClick() {
                        @Override
                        public void onClick() {
                            showTab(TAB_LAN);
                        }
                    },
                    getString(R.string.know), null);
        } else if (P2pManager.ST_IDLE.equals(st)) {
            btnP2pAnswer.setVisibility(View.GONE);
        }
        if (P2pManager.ST_CONNECTING.equals(st)) {
            btnP2pAnswer.setVisibility(View.GONE);
        }
        syncP2pUi();
    }

    private android.app.Dialog dlgSignal;
    private android.graphics.Bitmap dlgSignalBmp;

    private void dismissSignalDialog() {
        if (dlgSignal != null) {
            try { dlgSignal.dismiss(); } catch (Throwable ignored) {}
            dlgSignal = null;
        }
    }

    private void showSignalDialog(String title, String hint, String code) {
        if (code == null || code.length() == 0) return;
        if (isFinishing() || isDestroyed()) return;
        dismissSignalDialog(); // 连点两次/邀请码→应答码：先关旧的，别叠窗
        final android.app.Dialog d = Ui.newDialog(this);
        dlgSignal = d;
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_signal);
        ((TextView) d.findViewById(R.id.dlg_sig_title)).setText(title);
        ((TextView) d.findViewById(R.id.dlg_sig_hint)).setText(hint);
        ((TextView) d.findViewById(R.id.dlg_sig_code)).setText(code);
        final ImageView qr = (ImageView) d.findViewById(R.id.dlg_sig_qr);
        // 二维码在后台生成：1-2KB 信令串在低端机上要几百毫秒，主线程会直接卡住
        final int px = (int) (220 * getResources().getDisplayMetrics().density);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = QrUtil.encode(code, px);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed() || dlgSignal != d) {
                            if (bmp != null) bmp.recycle();
                            return;
                        }
                        if (bmp != null) {
                            dlgSignalBmp = bmp;
                            qr.setImageBitmap(bmp);
                            qr.setVisibility(View.VISIBLE);
                            if (!Motion.reduced(MainActivity.this)) {
                                qr.setAlpha(0f);
                                qr.setScaleX(0.82f);
                                qr.setScaleY(0.82f);
                                qr.animate().alpha(1f).scaleX(1f).scaleY(1f)
                                        .setDuration(Motion.SPRING_POP.settleMs())
                                        .setInterpolator(Motion.SPRING_POP).start();
                            }
                        } else {
                            qr.setVisibility(View.GONE);
                        }
                    }
                });
            }
        }, "lanmesh-qr").start();
        d.findViewById(R.id.dlg_sig_copy).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copy(((TextView) d.findViewById(R.id.dlg_sig_code)).getText().toString());
            }
        });
        d.findViewById(R.id.dlg_sig_close).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
            w.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface dialog) {
                if (dlgSignal == d) dlgSignal = null;
                if (dlgSignalBmp != null) {
                    try { dlgSignalBmp.recycle(); } catch (Throwable ignored) {}
                    dlgSignalBmp = null;
                }
            }
        });
        d.show();
        Ui.animateDialogIn(d, false);
    }

    private final java.util.ArrayDeque<NetService.FileRequest> fileQueue =
            new java.util.ArrayDeque<NetService.FileRequest>();
    private boolean fileShowing = false;

    /** 同一个请求对象只排队一次：事件派发和回到前台补齐可能都送来同一个。 */
    private final java.util.Set<NetService.FileRequest> seenFileRequests =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<NetService.FileRequest, Boolean>());

    private void enqueueFileRequest(NetService.FileRequest req) {
        if (req == null) return;
        if (!seenFileRequests.add(req)) return;
        fileQueue.add(req);
        showNextFileRequest();
    }

    /** 回到前台补齐"当时没有界面、还没被回答"的请求。 */
    private void replayPendingFileRequests() {
        NetService s = core.service();
        if (s == null) return;
        try {
            for (NetService.FileRequest r : s.pendingFileRequests()) enqueueFileRequest(r);
        } catch (Throwable ignored) {
        }
    }

    private void showNextFileRequest() {
        if (fileShowing) return;
        final NetService.FileRequest req = fileQueue.poll();
        if (req == null) return;
        if (isFinishing() || isDestroyed()) return;
        fileShowing = true;
        // 文案与三个按钮由 FileRequestDialog 统一负责（点外部/返回 = 拒收也写在那里）
        android.app.Dialog dlg = FileRequestDialog.show(this, req);
        if (dlg == null) {
            fileShowing = false;
            return;
        }
        // 关闭后推进队列（答案已经由对话框发出，这里只管"弹下一个"）
        dlg.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface dialog) {
                fileShowing = false;
                pageRow.post(new Runnable() {
                    @Override
                    public void run() {
                        showNextFileRequest();
                    }
                });
            }
        });
    }

    /** 同一个请求对象只弹一次：Bus 事件与回前台补齐可能送来同一个。 */
    private final java.util.Set<NetService.TrustRequest> seenTrustRequests =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<NetService.TrustRequest, Boolean>());

    private void enqueueTrust(NetService.TrustRequest req) {
        if (req == null) return;
        if (!seenTrustRequests.add(req)) return;
        trustQueue.add(req);
        showNextTrust();
    }

    /** 回前台补齐：Bus 事件在 App 不在前台时会丢，信任弹窗不能像以前那样永久消失。 */
    private void replayPendingTrust() {
        NetService s = core.service();
        if (s == null) return;
        try {
            for (NetService.TrustRequest r : s.pendingTrustRequests()) enqueueTrust(r);
        } catch (Throwable ignored) {
        }
    }

    private void showNextTrust() {
        if (trustShowing) return;
        final NetService.TrustRequest req = trustQueue.poll();
        if (req == null) return;
        trustShowing = true;
        String msg = getString(R.string.trust_msg,
                TextUtils.isEmpty(req.nickname) ? getString(R.string.unknown_peer) : req.nickname,
                Util.shortId(req.deviceId));
        android.app.Dialog dlg = Ui.confirm(this, getString(R.string.trust_title), msg,
                getString(R.string.trust_allow), new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        answer(req, true);
                    }
                },
                getString(R.string.trust_deny), new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        answer(req, false);
                    }
                });
        // 点外部/返回键也能关掉：不复位标志的话 trustShowing 永久为 true，
        // 之后所有信任请求都只入队不弹窗，对端一直等到超时。
        // 注意：关掉弹窗≠拒绝——原来这里走 answer(req,false) 会往 deny 名单写一条
        // 永久记录（而且没有解除入口），误触一下这台设备就再也连不上了。改成"没作答"。
        if (dlg != null) {
            dlg.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(android.content.DialogInterface dialog) {
                    if (!trustShowing) return;
                    trustShowing = false;
                    NetService s = core.service();
                    if (s != null) s.dismissTrust(req.deviceId);
                    pageRow.post(new Runnable() {
                        @Override
                        public void run() {
                            showNextTrust();
                        }
                    });
                }
            });
        }
    }

    private void answer(NetService.TrustRequest req, boolean allow) {
        NetService s = core.service();
        if (s != null) s.answerTrust(req.deviceId, allow);
        trustShowing = false;
        refresh();
        pageRow.post(new Runnable() {
            @Override
            public void run() {
                showNextTrust();
            }
        });
    }

    /** Android 13 起前台服务的通知要用户点头，否则通知不可见、保活效果打折。 */
    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9301);
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 工具页 ----------------

    private LinearLayout histRows;
    private HistoryAdapter histAdapter;
    private com.jiuyue.lanmesh.ui.AnimSwitch swToolsDav;
    private com.jiuyue.lanmesh.ui.AnimSwitch swToolsClip;
    private boolean updatingTools;
    /** 用户点了 WebDAV 开关、被我们送去「所有文件访问」授权页，回来后接着开启。 */
    private boolean davPendingEnable = false;

    private void setupToolsPage() {
        if (pageTools == null) return;

        android.view.View btnQr = pageTools.findViewById(R.id.btn_tools_web_qr);
        android.view.View btnOpen = pageTools.findViewById(R.id.btn_tools_web_open);
        android.view.View btnCopy = pageTools.findViewById(R.id.btn_tools_web_copy);
        if (btnCopy != null) {
            btnCopy.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String url = webUrl();
                    if (url == null) {
                        Ui.toast(MainActivity.this, "网页端没在运行，先打开右边的开关");
                        return;
                    }
                    copy(url);
                }
            });
        }
        if (btnQr != null) {
            btnQr.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showWebQr();
                }
            });
        }
        if (btnOpen != null) {
            btnOpen.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String url = webUrl();
                    if (url == null) {
                        Ui.toast(MainActivity.this, "网页端没在运行，先打开局域网传输");
                        return;
                    }
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
                    } catch (Throwable t) {
                        Ui.toast(MainActivity.this, "没有可用的浏览器");
                    }
                }
            });
        }

        swToolsWeb = (com.jiuyue.lanmesh.ui.AnimSwitch) pageTools.findViewById(R.id.sw_tools_web);
        if (swToolsWeb != null) {
            swToolsWeb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    if (updatingTools) return;
                    setWebShare(checked);
                }
            });
        }
        android.view.View btnToolsClip = pageTools.findViewById(R.id.btn_tools_clip);
        if (btnToolsClip != null) {
            btnToolsClip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sendClipboardToWeb();
                }
            });
        }

        swToolsDav = (com.jiuyue.lanmesh.ui.AnimSwitch) pageTools.findViewById(R.id.sw_tools_dav);
        android.view.View rowDav = pageTools.findViewById(R.id.row_tools_dav);
        if (rowDav != null) {
            rowDav.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (swToolsDav != null) swToolsDav.toggle();
                }
            });
        }
        if (swToolsDav != null) {
            swToolsDav.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    if (updatingTools) return;
                    if (!checked) {
                        davPendingEnable = false;
                        core.prefs.setWebdavEnabled(false);
                        refreshTools();
                        Ui.toast(MainActivity.this, "WebDAV 已关闭");
                        return;
                    }
                    if (needsAllFilesPermission()) {
                        // 没有「所有文件访问」权限，开了也只能看应用自己那一小块：
                        // 先跳到系统授权页，回来再接着问密码
                        davPendingEnable = openAllFilesSettings();
                        refreshTools(); // 开关先回到"关"，等授权回来再走下一步
                        return;
                    }
                    askDavPassword(true);
                }
            });
        }
        android.view.View davPw = pageTools.findViewById(R.id.btn_tools_dav_pw);
        if (davPw != null) {
            davPw.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    askDavPassword(false);
                }
            });
            Ui.pressable(davPw);
        }

        swToolsClip = (com.jiuyue.lanmesh.ui.AnimSwitch) pageTools.findViewById(R.id.sw_tools_clip);
        android.view.View rowClip = pageTools.findViewById(R.id.row_tools_clip);
        if (rowClip != null) {
            rowClip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (swToolsClip != null) swToolsClip.toggle();
                }
            });
        }
        if (swToolsClip != null) {
            swToolsClip.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    if (updatingTools) return;
                    core.prefs.setClipSyncEnabled(checked);
                    applyClipSync(checked);
                    refreshTools();
                }
            });
        }

        android.widget.Button clear = (android.widget.Button) pageTools.findViewById(R.id.btn_tools_hist_clear);
        if (clear != null) {
            clear.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    com.jiuyue.lanmesh.ui.Ui.alert(MainActivity.this, "清空传输记录？", null, "清空", new com.jiuyue.lanmesh.ui.Ui.OnClick() {
                        @Override
                        public void onClick() {
                            History.clear(MainActivity.this);
                            refreshTools();
                        }
                    });
                }
            });
        }

        histRows = (LinearLayout) pageTools.findViewById(R.id.hist_rows);
        if (histRows != null) {
            histAdapter = new HistoryAdapter(this, new java.util.ArrayList<History.Entry>(),
                    new HistoryAdapter.OnHistoryAction() {
                        @Override
                        public void onItemClick(History.Entry e) {
                            if (e == null) return;
                            if (e.dir == History.DIR_RECV && e.ok && e.localPath != null) {
                                openAnyPath(e.localPath);
                            } else if (e.dir == History.DIR_SEND && e.peerId != null) {
                                resendEntry(e);
                            }
                        }

                        @Override
                        public void onItemLongClick(final History.Entry e) {
                            if (e == null) return;
                            com.jiuyue.lanmesh.ui.Ui.alert(MainActivity.this, "删除这条记录？", null, "删除", new com.jiuyue.lanmesh.ui.Ui.OnClick() {
                                @Override
                                public void onClick() {
                                    History.remove(MainActivity.this, e.ts);
                                    refreshTools();
                                }
                            });
                        }
                    });
        }
    }

    private void refreshTools() {
        if (pageTools == null) return;
        android.widget.TextView tvUrl = (android.widget.TextView) pageTools.findViewById(R.id.tv_tools_web_url);
        if (tvUrl != null) {
            String url = webUrl();
            tvUrl.setText(url == null ? "网页端已关闭 · 打开右边的开关" : url);
        }
        android.widget.TextView tvDav = (android.widget.TextView) pageTools.findViewById(R.id.tv_tools_dav_url);
        if (tvDav != null) {
            String ip = cachedIp != null ? cachedIp : Util.localIpv4(this);
            NetService s = core.service();
            int port = s == null ? 0 : s.getWebPort();
            if (ip == null || port <= 0) {
                tvDav.setText("服务未启动");
            } else if (!core.prefs.webdavEnabled()) {
                tvDav.setText("已关闭 · 打开开关后这里会显示地址");
            } else {
                // WebDAV 与网页共用根路径，靠请求方法区分（PROPFIND 走 DAV、GET 走网页）
                tvDav.setText("http://" + ip + ":" + port + "/");
            }
        }
        android.widget.TextView davPw = (android.widget.TextView) pageTools.findViewById(R.id.btn_tools_dav_pw);
        if (davPw != null) {
            // 这一行密码两处都用：WebDAV（映射驱动器）和网页端的「文件」页。
            // 所以网页端开着就要显示，不能只在 WebDAV 开启时才露出来——
            // 否则网页端让人去「工具」页找密码，那儿却没有。
            showCollapsible(davPw, core.prefs.webdavEnabled() || isWebRunning());
            davPw.setText("密码：" + core.prefs.webdavPassword() + " · 点一下可以改");
        }
        android.widget.TextView davHint = (android.widget.TextView) pageTools.findViewById(R.id.tv_tools_dav_hint);
        if (davHint != null) {
            // 不开启时说明收起来，页面只留一行开关，清爽
            showCollapsible(davHint, core.prefs.webdavEnabled());
            boolean allFiles = Build.VERSION.SDK_INT < 30
                    || android.os.Environment.isExternalStorageManager();
            if (allFiles) {
                davHint.setText("在电脑的「此电脑」里点「映射网络驱动器」，填上面的地址，"
                        + "用户名随便填，密码用上面那一行。只能看和下载，不能改。"
                        + "网页端逛手机文件也要这个密码。");
                davHint.setOnClickListener(null);
            } else {
                davHint.setText("当前只能浏览应用自己的目录。点这里授予「所有文件访问」，才能在整个存储里浏览和下载。");
                davHint.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openAllFilesSettings();
                    }
                });
            }
        }
        android.view.View clipHint = pageTools.findViewById(R.id.tv_tools_clip_hint);
        if (clipHint != null) {
            showCollapsible(clipHint, core.prefs.clipSyncEnabled());
        }
        updatingTools = true;
        if (swToolsWeb != null) swToolsWeb.setChecked(isWebRunning());
        if (swToolsDav != null) swToolsDav.setChecked(core.prefs.webdavEnabled());
        if (swToolsClip != null) swToolsClip.setChecked(core.prefs.clipSyncEnabled());
        updatingTools = false;
        if (histAdapter != null) {
            java.util.List<History.Entry> data = History.list(this);
            histAdapter.setData(data);
            boolean emptyHist = data.isEmpty();
            if (histRows != null) {
                histRows.removeAllViews();
                if (!emptyHist) {
                    histRows.setVisibility(View.VISIBLE);
                    for (int i = 0; i < data.size(); i++) {
                        View row = histAdapter.getView(i, null, histRows);
                        Ui.pressable(row);
                        histRows.addView(row);
                    }
                } else {
                    histRows.setVisibility(View.GONE);
                }
            }
            View empty = pageTools.findViewById(R.id.tv_tools_hist_empty);
            if (empty != null) {
                if (emptyHist && empty.getVisibility() != View.VISIBLE) {
                    empty.setVisibility(View.VISIBLE);
                    if (Motion.reduced(this)) {
                        empty.setAlpha(1f);
                        empty.setTranslationY(0f);
                    } else {
                        Motion.reveal(empty, 0L, 6f);
                    }
                } else if (!emptyHist) {
                    empty.animate().cancel();
                    empty.setVisibility(View.GONE);
                    empty.setAlpha(1f);
                    empty.setTranslationY(0f);
                }
            }
            android.view.View clearHist = pageTools.findViewById(R.id.btn_tools_hist_clear);
            if (clearHist != null) {
                if (emptyHist) {
                    clearHist.animate().cancel();
                    clearHist.setVisibility(View.GONE);
                    clearHist.setAlpha(1f);
                } else if (clearHist.getVisibility() != View.VISIBLE) {
                    clearHist.setVisibility(View.VISIBLE);
                    if (Motion.reduced(this)) {
                        clearHist.setAlpha(1f);
                    } else {
                        clearHist.setAlpha(0f);
                        clearHist.animate().alpha(1f).setDuration(220L)
                                .setInterpolator(Motion.EMPHASIZED_DECELERATE).start();
                    }
                }
            }
        }
    }

    /** 工具页开关下面的说明/密码行：展开时轻轻浮起，收起时直接让位给下方内容。 */
    private void showCollapsible(android.view.View v, boolean show) {
        if (v == null) return;
        if (show) {
            if (v.getVisibility() != View.VISIBLE) {
                v.setVisibility(View.VISIBLE);
                if (Motion.reduced(this)) {
                    v.setAlpha(1f);
                    v.setTranslationY(0f);
                } else {
                    Motion.reveal(v, 0L, 6f);
                }
            }
        } else if (v.getVisibility() != View.GONE) {
            v.animate().cancel();
            v.setVisibility(View.GONE);
            v.setAlpha(1f);
            v.setTranslationY(0f);
        }
    }

    /**
     * Android 11+ 的「所有文件访问」权限：没有它，WebDAV 只能看到应用自己那一小块目录。
     * 低版本没有这个权限门，直接算"已有"。
     */
    private boolean needsAllFilesPermission() {
        return Build.VERSION.SDK_INT >= 30
                && !android.os.Environment.isExternalStorageManager();
    }

    /** 跳到系统的「所有文件访问」授权页。这台机器没有这个页面就返回 false。 */
    private boolean openAllFilesSettings() {
        Ui.toast(this, "请授予「所有文件访问」，回来继续开启 WebDAV");
        try {
            Intent i = new Intent("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION");
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
            return true;
        } catch (Throwable t) {
            try {
                startActivity(new Intent("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION"));
                return true;
            } catch (Throwable t2) {
                Ui.toast(this, "这台机器没有「所有文件访问」的设置页");
                return false;
            }
        }
    }

    /**
     * WebDAV 密码对话框。alsoEnable=true 是"开启流程"：确认后顺手把开关打开；
     * false 是"改密码"。取消时开关状态由 refreshTools 按 prefs 复位。
     */
    private void askDavPassword(final boolean alsoEnable) {
        android.app.Dialog d = Ui.input(this,
                alsoEnable ? "给 WebDAV 设个密码" : "改 WebDAV 密码",
                "电脑或网页端连进来时输这个，随便设，别用太简单的",
                core.prefs.webdavPassword(),
                new Ui.OnText() {
                    @Override
                    public void onText(String text) {
                        String pw = text == null ? "" : text.trim();
                        if (pw.length() == 0) {
                            Ui.toast(MainActivity.this, alsoEnable
                                    ? "密码不能为空，WebDAV 没有开启" : "密码不能为空，没改");
                            refreshTools();
                            return;
                        }
                        core.prefs.setWebdavPassword(pw);
                        if (alsoEnable) core.prefs.setWebdavEnabled(true);
                        refreshTools();
                        Ui.toast(MainActivity.this, alsoEnable ? "WebDAV 已开启" : "WebDAV 密码已改");
                    }
                });
        if (d != null && alsoEnable) {
            // 用户点了取消（或点外面）→ 开关还在"开"的视觉态，按 prefs 复位
            d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(android.content.DialogInterface di) {
                    if (!core.prefs.webdavEnabled()) refreshTools();
                }
            });
        }
    }

    private void showWebQr() {
        final String url = webUrl();
        if (url == null) {
            Ui.toast(this, "网页端没在运行，先打开局域网传输");
            return;
        }
        Ui.showQr(this, "手机浏览器扫这个", url, url, "关闭", null);
    }

    /** 剪贴板同步开关。只推给已信任且在线的设备，不广播给本网段任何人。 */
    private void applyClipSync(boolean on) {
        if (!on) {
            ClipSync.stop(this);
            return;
        }
        boolean ok = ClipSync.start(this, new ClipSync.Listener() {
            @Override
            public void onClipboardText(final String text) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        pushClipToTrusted(text);
                    }
                });
            }
        });
        if (!ok) Ui.toast(this, "剪贴板同步没能启动（部分系统限制后台读取）");
    }

    private void pushClipToTrusted(String text) {
        List<Peer> peers = core.peers.list();
        int sent = 0;
        for (Peer p : peers) {
            if (p.deviceId == null) continue;
            if (!core.prefs.isTrusted(p.deviceId)) continue;
            if (!p.isOnline(System.currentTimeMillis())) continue;
            if (p.isLocalSend()) continue;
            NetService s = core.service();
            if (s == null) continue;
            ChatMessage m = new ChatMessage();
            m.peerDeviceId = p.deviceId;
            m.direction = ChatMessage.DIR_OUT;
            m.type = ChatMessage.TYPE_TEXT;
            m.text = text;
            m.status = ChatMessage.ST_SENDING;
            core.messages.append(m);
            s.sendText(p, m);
            sent++;
        }
        if (sent > 0 && adapter != null) adapter.notifyDataSetChanged();
    }

    /**
     * 传输记录里的 localPath 可能是 content://（用户在设置里选了系统保存目录时，
     * Session.copyToTree 返回的就是这种 URI）。原来一律 new File(path).exists()，
     * 于是这类记录点了永远是「文件已不在原位置」。
     */
    private void openAnyPath(String p) {
        if (p == null || p.length() == 0) return;
        if (p.startsWith("content://")) {
            try {
                android.net.Uri u = android.net.Uri.parse(p);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(u, guessMime(p));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t) {
                Ui.toast(this, "没有能打开它的应用");
            }
            return;
        }
        openLocal(new File(p));
    }

    private void openLocal(File f) {
        if (f == null || !f.exists()) {
            Ui.toast(this, "文件已不在原位置");
            return;
        }
        try {
            android.net.Uri u = androidx.core.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".files", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, guessMime(f.getName()));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Ui.toast(this, "没有能打开它的应用");
        }
    }

    private void resendEntry(History.Entry e) {
        Peer p = core.peers.get(e.peerId);
        if (p == null) {
            Ui.toast(this, "这台设备已不在列表里");
            return;
        }
        Intent i = new Intent(this, ChatActivity.class);
        i.putExtra(ChatActivity.EXTRA_PEER_ID, p.deviceId);
        openChat(i);
    }

    /** 打开聊天页统一走这里：系统窗口动画已关，ChatActivity 自己负责整页右滑推入。 */
    private void openChat(Intent i) {
        startActivity(i);
    }

    private static String guessMime(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".mp4") || n.endsWith(".mkv")) return "video/*";
        if (n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".wav")) return "audio/*";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".webp") || n.endsWith(".gif")) return "image/*";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "*/*";
    }

    // ---------------- 分享入口 ----------------

    /**
     * 一对多：同一个文件同时发给多台设备。
     * 每台各走一遍正常的 sendFile，所以在各自的会话里都能看到进度和记录，
     * 不需要为广播单独设计一套状态。
     */
    private void broadcastFiles(List<Peer> targets, File[] files) {
        NetService s = core.service();
        if (s == null) {
            Ui.toast(this, "服务未启动");
            return;
        }
        int n = 0;
        for (Peer p : targets) {
            if (p.isLocalSend() && core.prefs.encEnabled()) {
                // LocalSend 只支持明文，加密开着的时候不能发
                continue;
            }
            for (File f : files) {
                if (f == null || !f.isFile() || f.length() <= 0) continue;
                ChatMessage m = new ChatMessage();
                m.peerDeviceId = p.deviceId;
                m.direction = ChatMessage.DIR_OUT;
                m.type = ChatMessage.TYPE_FILE;
                m.fileId = java.util.UUID.randomUUID().toString();
                m.fileName = Util.safeFileName(f.getName());
                m.fileSize = f.length();
                m.status = ChatMessage.ST_SENDING;
                m.sourcePath = f.getAbsolutePath();
                core.messages.append(m);
                s.transfers().sendFile(p, m, android.net.Uri.fromFile(f), f.getAbsolutePath());
                n++;
            }
        }
        if (n > 0) {
            Ui.toast(this, "已开始向 " + targets.size() + " 台设备发送");
            refresh();
        } else {
            Ui.toast(this, "没有可发送的文件");
        }
    }

    /**
     * 从系统分享进来的文件已经被 ShareReceiverActivity 落成临时文件，
     * 这里只负责让用户选一台设备发出去。选完立刻清空目录，
     * 避免下次启动又弹一遍。
     */
    /** 纯文本分享进来的内容（浏览器/笔记的"分享到"），等主界面起来再问发给谁 */
    private String pendingShareText;

    private String takeShareText() {
        try {
            Intent it = getIntent();
            if (it == null) return null;
            String t = it.getStringExtra("from_share_text");
            if (t != null) it.removeExtra("from_share_text");
            if (t == null) return null;
            t = t.trim();
            return t.length() == 0 ? null : t;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 文本分享：选一台在线设备，把内容带进聊天页的输入框 */
    private void checkShareText() {
        final String text = pendingShareText;
        pendingShareText = null;
        if (text == null || text.length() == 0) return;
        List<Peer> peers = core.peers.list();
        final List<Peer> online = new java.util.ArrayList<Peer>();
        long nowMs = System.currentTimeMillis();
        for (Peer p : peers) if (p.isOnline(nowMs)) online.add(p);
        if (online.isEmpty()) {
            // 没有在线设备：别把内容丢掉，放进剪贴板让用户自己粘
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("share", text));
                }
            } catch (Throwable ignored) {
            }
            Ui.toast(this, "没有在线设备，分享的文字已复制到剪贴板");
            return;
        }
        String[] names = new String[online.size()];
        for (int i = 0; i < online.size(); i++) names[i] = online.get(i).displayName();
        Ui.OnClick[] cbs = new Ui.OnClick[online.size()];
        for (int i = 0; i < online.size(); i++) {
            final Peer p = online.get(i);
            cbs[i] = new Ui.OnClick() {
                @Override
                public void onClick() {
                    Intent i2 = new Intent(MainActivity.this, ChatActivity.class);
                    i2.putExtra(ChatActivity.EXTRA_PEER_ID, p.deviceId);
                    i2.putExtra(ChatActivity.EXTRA_DRAFT_TEXT, text);
                    openChat(i2);
                }
            };
        }
        Ui.sheet(this, "把这段文字发给", names, cbs);
    }

    private boolean hasPendingShare() {
        try {
            File[] fs = ShareReceiverActivity.shareDir(this).listFiles();
            return fs != null && fs.length > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private void checkShareInbox() {
        final File dir = ShareReceiverActivity.shareDir(this);
        File[] fs = dir.listFiles();
        if (fs == null || fs.length == 0) return;
        final File[] files = fs.clone();
        java.util.Arrays.sort(files, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        List<Peer> peers = core.peers.list();
        final List<Peer> online = new java.util.ArrayList<Peer>();
        long nowMs = System.currentTimeMillis();
        for (Peer p : peers) if (p.isOnline(nowMs)) online.add(p);
        if (online.isEmpty()) {
            Ui.toast(this, "附近还没有在线设备，文件已暂存，等设备上线后再分享一次");
            return;
        }
        final String[] names = new String[online.size() + 1];
        for (int i = 0; i < online.size(); i++) names[i] = online.get(i).displayName();
        names[online.size()] = "全部 " + online.size() + " 台设备一起发";
        Ui.OnClick[] cbs = new Ui.OnClick[names.length];
        for (int i = 0; i < online.size(); i++) {
            final Peer p = online.get(i);
            cbs[i] = new Ui.OnClick() {
                @Override
                public void onClick() {
                    java.util.ArrayList<String> paths = new java.util.ArrayList<String>();
                    for (File f : files) paths.add(f.getAbsolutePath());
                    Intent i2 = new Intent(MainActivity.this, ChatActivity.class);
                    i2.putExtra(ChatActivity.EXTRA_PEER_ID, p.deviceId);
                    i2.putStringArrayListExtra(ChatActivity.EXTRA_SEND_FILES, paths);
                    openChat(i2);
                }
            };
        }
        cbs[online.size()] = new Ui.OnClick() {
            @Override
            public void onClick() {
                broadcastFiles(online, files);
            }
        };
        // 选中设备后由发送侧负责这些临时文件，这里绝不能删：
        // ChatActivity 是延迟 700ms 才去读的，广播也是异步起的线程
        Ui.sheet(this, "发送 " + files.length + " 个文件到", names, cbs);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("from_share", false)) {
            pendingShareText = takeShareText();
            checkShareText();
            checkShareInbox();
        }
    }
}
