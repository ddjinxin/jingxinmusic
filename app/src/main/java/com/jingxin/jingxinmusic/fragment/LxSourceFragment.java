package com.jingxin.jingxinmusic.fragment;

import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.jingxin.jingxinmusic.HostActivity;
import com.jingxin.jingxinmusic.R;
import com.jingxin.jingxinmusic.lx.LxScriptRuntime;
import com.jingxin.jingxinmusic.lx.LxScriptStore;
import com.jingxin.jingxinmusic.model.NetSource;
import com.jingxin.jingxinmusic.util.NetSourceStore;
import com.jingxin.jingxinmusic.util.ThemeColors;

import java.util.List;

/**
 * 洛雪音源管理页：脚本库（导入/启用/删除）+ 默认音质。
 * 脚本格式与洛雪完全互通（明文 JS 或 gz_+Base64）；切换脚本时沙箱整箱重建。
 * 榜单浏览已并入云盘目录模式（LxProvider，从云盘Tab洛雪源卡进入）。
 */
public class LxSourceFragment extends BaseFloatFragment {

    private boolean isNightMode;
    private View rootView;
    private LinearLayout layoutScripts;
    private TextView tvEmpty;
    private com.jingxin.jingxinmusic.view.FilePickerView importPicker; // 脚本导入文件叠层（车机无 DocumentsUI，统一应用内选择器）

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        rootView = inflater.inflate(R.layout.fragment_lx_source, container, false);
        isNightMode = requireContext().getSharedPreferences("theme", android.content.Context.MODE_PRIVATE)
                .getBoolean("isNight", true);
        ThemeColors.init(requireContext());

        layoutScripts = rootView.findViewById(R.id.layout_script_list);
        tvEmpty = rootView.findViewById(R.id.tv_empty);

        ImageView btnBack = rootView.findViewById(R.id.btn_back);
        btnBack.setOnClickListener(v -> {
            if (getActivity() instanceof HostActivity) requireActivity().onBackPressed();
        });

        // 音质偏好：无损优先（默认）/ 最高有损优先 / 省流优先
        final LxScriptStore store = LxScriptStore.get(requireContext());
        Button qLossless = rootView.findViewById(R.id.btn_qlossless);
        Button q320 = rootView.findViewById(R.id.btn_q320);
        Button q128 = rootView.findViewById(R.id.btn_q128);
        refreshQualityButtons(qLossless, q320, q128, store.getQualityPref());
        qLossless.setOnClickListener(v -> {
            store.setQualityPref(LxScriptStore.PREF_LOSSLESS);
            refreshQualityButtons(qLossless, q320, q128, LxScriptStore.PREF_LOSSLESS);
        });
        q320.setOnClickListener(v -> {
            store.setQualityPref("320k");
            refreshQualityButtons(qLossless, q320, q128, "320k");
        });
        q128.setOnClickListener(v -> {
            store.setQualityPref("128k");
            refreshQualityButtons(qLossless, q320, q128, "128k");
        });

        // 导入脚本：应用内文件浏览器叠层（同壁纸选择方案）——不依赖系统
        // DocumentsUI，车机精简 ROM（No Activity found to handle OPEN_DOCUMENT）也能用
        Button btnImport = rootView.findViewById(R.id.btn_import_script);
        btnImport.setOnClickListener(v -> {
            if (importPicker != null) return; // 已打开
            final java.io.File[] startHint = { null };
            importPicker = new com.jingxin.jingxinmusic.view.FilePickerView(
                    requireContext(), new String[]{".js", ".json"}, false,
                    picked -> handlePickedScript(picked));
            importPicker.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            ((ViewGroup) rootView).addView(importPicker);
            importPicker.bringToFront();
        });

        registerThemeReceiver();
        applyTheme();
        rebuildList();
        return rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        rebuildList();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        if (importPicker != null) {
            importPicker.close();
            importPicker = null;
        }
        unregisterThemeReceiver();
    }

    @Override
    protected void onThemeNightChanged(boolean isNight) {
        if (isNightMode == isNight) return;
        isNightMode = isNight;
        applyTheme();
        rebuildList();
    }

    /** 文件选择叠层选中脚本后的导入链路（同原 onActivityResult） */
    private void handlePickedScript(java.io.File picked) {
        importPicker = null; // 选完已自动关层
        String hintName = picked.getName();
        // 子线程不能碰 requireContext()：先取 application context，避免导入后立即退出页面时线程崩
        final android.content.Context appCtx = requireContext().getApplicationContext();
        final Uri uri = Uri.fromFile(picked);
        new Thread(() -> {
            final String err = LxScriptStore.get(appCtx)
                    .saveFromStream(appCtx, uri, hintName);
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                if (!isAdded()) return;
                if (err == null) {
                    // 同名脚本再导入时 runtime 只比文件名会继续跑旧内容，必须强制作废旧引擎
                    LxScriptRuntime.getInstance(appCtx).reset();
                    Toast.makeText(appCtx, "脚本已导入并启用", Toast.LENGTH_SHORT).show();
                    enterLxCatalog();
                } else {
                    Toast.makeText(appCtx, err, Toast.LENGTH_LONG).show();
                }
                rebuildList();
            });
        }, "LxImport").start();
    }

    // ===== 列表 =====

    private void rebuildList() {
        if (layoutScripts == null) return;
        LxScriptStore store = LxScriptStore.get(requireContext());
        final List<LxScriptStore.ScriptInfo> scripts = store.list();
        String active = store.getActive();
        layoutScripts.removeAllViews();
        tvEmpty.setVisibility(scripts.isEmpty() ? View.VISIBLE : View.GONE);
        for (LxScriptStore.ScriptInfo s : scripts) {
            layoutScripts.addView(buildRow(s, active != null && active.equals(s.fileName)));
        }
    }

    private View buildRow(final LxScriptStore.ScriptInfo s, final boolean active) {
        int textPrimary = isNightMode ? ThemeColors.nightTextPrimary() : ThemeColors.dayTextPrimary();
        int textSecondary = isNightMode ? ThemeColors.nightTextSecondary() : ThemeColors.dayTextSecondary();
        int itemBg = isNightMode ? ThemeColors.nightItemBg() : ThemeColors.dayItemBg();
        int accent = active ? 0xFF4CAF50 : (isNightMode ? ThemeColors.nightDivider() : ThemeColors.dayDivider());

        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        row.setPadding(pad, dp(10), pad, dp(10));
        GradientDrawable card = new GradientDrawable();
        card.setColor(itemBg);
        card.setCornerRadius(dp(10));
        card.setStroke(1, accent);
        row.setBackground(card);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);

        // 第一行：状态点 + 名称 + 版本
        LinearLayout head = new LinearLayout(requireContext());
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);

        View dot = new View(requireContext());
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(active ? 0xFF4CAF50 : 0xFF888888);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(8);
        dot.setLayoutParams(dotLp);
        head.addView(dot);

        TextView tvName2 = new TextView(requireContext());
        tvName2.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        tvName2.setText(s.name + (s.version.isEmpty() ? "" : "  v" + s.version.replace("v", "")));
        tvName2.setTextSize(16);
        tvName2.setTextColor(textPrimary);
        tvName2.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tvName2.setSingleLine(true);
        tvName2.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(tvName2);

        Button btnDelete = mkOp("删除", 0xFFFF5252);
        btnDelete.setOnClickListener(v -> confirmDelete(s));
        head.addView(btnDelete);
        row.addView(head);

        // 第二行：作者 + 描述
        TextView tvSub = new TextView(requireContext());
        String sub = (s.author.isEmpty() ? "" : s.author + " · ") + s.description;
        tvSub.setTextSize(12);
        tvSub.setTextColor(textSecondary);
        tvSub.setSingleLine(true);
        tvSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvSub.setText(sub);
        if (!sub.isEmpty()) row.addView(tvSub);

        // 点击整行 = 启用该脚本（已是当前脚本时不重建，防误触杀掉在途解析）
        row.setOnClickListener(v -> {
            if (active) {
                Toast.makeText(requireContext(), "「" + s.name + "」已在启用中", Toast.LENGTH_SHORT).show();
                return;
            }
            LxScriptStore.get(requireContext()).setActive(s.fileName);
            LxScriptRuntime.getInstance(requireContext()).reset();
            Toast.makeText(requireContext(), "已切换脚本：" + s.name, Toast.LENGTH_SHORT).show();
            rebuildList();
            enterLxCatalog();
        });
        return row;
    }

    /** 导入/切换脚本成功后直接回洛雪目录根（平台 → 榜单），不停留在音源设置页 */
    private void enterLxCatalog() {
        if (!(getActivity() instanceof HostActivity)) return;
        HostActivity host = (HostActivity) getActivity();
        NetSourceStore store = NetSourceStore.getInstance(requireContext());
        store.ensureLxSource();
        NetSource lx = store.findByType(NetSource.TYPE_LX);
        if (lx == null) return;
        store.setActiveId(lx.id);
        // 清洛雪导航持久化：确保落在目录根，而非上次停留的平台/榜单
        try {
            requireContext().getSharedPreferences("webdav_nav_" + lx.id, android.content.Context.MODE_PRIVATE)
                    .edit().clear().apply();
        } catch (Exception ignored) {
        }
        host.pendingTab = 1;
        host.pendingLxRoot = true;
        // 悬浮态 Activity 已 onStop，popBackStack 会抛异常：照 HostActivity.onBackPressed 重建 MainFragment
        boolean resumed = host.getLifecycle().getCurrentState()
                == androidx.lifecycle.Lifecycle.State.RESUMED;
        if (com.jingxin.jingxinmusic.floatwindow.LecoFloatManager.getInstance().isFloating() || !resumed) {
            MainFragment mf = new MainFragment();
            mf.setAutoResumed(true);
            host.getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, mf)
                    .commitAllowingStateLoss();
        } else {
            host.getSupportFragmentManager().popBackStack(null,
                    androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE);
        }
    }

    private void confirmDelete(final LxScriptStore.ScriptInfo s) {
        if (com.jingxin.jingxinmusic.floatwindow.LecoFloatManager.getInstance().isFloating()) {
            Toast.makeText(requireContext(), "悬浮模式下暂不支持删除，请回全屏操作", Toast.LENGTH_SHORT).show();
            return;
        }
        new android.app.AlertDialog.Builder(requireContext())
                .setTitle("删除脚本")
                .setMessage("删除「" + s.name + "」？已缓存直链将一并清空。")
                .setPositiveButton("删除", (d, w) -> {
                    LxScriptStore.get(requireContext()).delete(s.fileName);
                    LxScriptRuntime.getInstance(requireContext()).reset();
                    rebuildList();
                    Toast.makeText(requireContext(), "已删除", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private Button mkOp(String text, int color) {
        Button b = new Button(requireContext(), null, 0);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(color);
        b.setBackground(null);
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private void refreshQualityButtons(Button qLossless, Button q320, Button q128, String cur) {
        boolean lossless = LxScriptStore.PREF_LOSSLESS.equals(cur);
        boolean is320 = "320k".equals(cur);
        qLossless.setBackgroundColor(lossless ? 0xFF4CAF50 : 0xFF666666);
        q320.setBackgroundColor(is320 ? 0xFF4CAF50 : 0xFF666666);
        q128.setBackgroundColor(!lossless && !is320 ? 0xFF4CAF50 : 0xFF666666);
        qLossless.setTextColor(0xFFFFFFFF);
        q320.setTextColor(0xFFFFFFFF);
        q128.setTextColor(0xFFFFFFFF);
    }

    private void applyTheme() {
        if (rootView == null) return;
        int textColor = isNightMode ? ThemeColors.nightTextPrimary() : ThemeColors.dayTextPrimary();
        int subTextColor = isNightMode ? ThemeColors.nightTextSecondary() : ThemeColors.dayTextSecondary();
        int dividerColor = isNightMode ? ThemeColors.nightDivider() : ThemeColors.dayDivider();
        rootView.findViewById(R.id.root_scroll).setBackgroundColor(
                isNightMode ? ThemeColors.nightBg() : ThemeColors.dayBg());
        ((TextView) rootView.findViewById(R.id.tv_title)).setTextColor(textColor);
        ((TextView) rootView.findViewById(R.id.tv_quality_label)).setTextColor(subTextColor);
        ((TextView) rootView.findViewById(R.id.tv_script_label)).setTextColor(subTextColor);
        ((TextView) rootView.findViewById(R.id.tv_hint)).setTextColor(subTextColor);
        tvEmpty.setTextColor(subTextColor);
        rootView.findViewById(R.id.divider_top).setBackgroundColor(dividerColor);
        ImageView btnBack = rootView.findViewById(R.id.btn_back);
        if (isNightMode) btnBack.clearColorFilter();
        else btnBack.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_IN);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
