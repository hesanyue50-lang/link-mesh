package com.jiuyue.lanmesh.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;

import com.jiuyue.lanmesh.core.Util;
import com.jiuyue.lanmesh.net.NetService;

/**
 * "某某要发文件给你"的确认框。
 *
 * 收文件的确认框有两个入口（聊天页 / 首页），还有两条触发路径（事件派发 /
 * 回到前台补齐没被回答的请求），逻辑只写一遍，避免两边文案和行为走偏。
 */
public final class FileRequestDialog {

    private FileRequestDialog() {}

    /**
     * @return 弹出来的 Dialog；调用方一般不用管它，返回 null 表示没法弹（页面在关闭）
     */
    public static Dialog show(final Activity a, final NetService.FileRequest req) {
        if (a == null || req == null || a.isFinishing() || a.isDestroyed()) return null;
        NetService svc = com.jiuyue.lanmesh.core.AppCore.get(a).service();

        // 对端是"一个传完再发下一个"，一批 N 个就会连着弹 N 次；这里给"本批全部接受"。
        String batchLine = req.batchTotal > 1
                ? "（本批第 " + req.batchIndex + "/" + req.batchTotal + " 个）\n" : "";
        String waitLine = "对方正在等待你的确认（" + humanWait(req.waitMs) + "不回应就自动拒绝）。";

        final NetService s = svc;
        Dialog d = Ui.confirmExtra(a, "收到文件",
                req.fileName + "\n" + Util.humanSize(req.size) + "\n" + batchLine + "\n" + waitLine,
                req.batchTotal > 1
                        ? "本批全部接受（共 " + req.batchTotal + " 个）"
                        : "2 分钟内自动接受",
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        if (s != null) s.answerFileBatch(req.deviceId);
                    }
                },
                "接受", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        if (s != null) s.answerFileAccept(req.deviceId, true);
                    }
                },
                "拒绝", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        if (s != null) s.answerFileAccept(req.deviceId, false);
                    }
                });
        if (d != null) {
            // 点外部 / 返回键 = 明确拒收。必须用 OnCancelListener 而不是 OnDismissListener：
            // 按钮点击走的也是 dismiss()，用 dismiss 会在"接受"之前先替用户拒一次
            // （实测表现为"点了接受却提示对方未接受"）。
            d.setOnCancelListener(new DialogInterface.OnCancelListener() {
                @Override
                public void onCancel(DialogInterface di) {
                    if (s != null) s.answerFileAccept(req.deviceId, false);
                }
            });
        }
        return d;
    }

    private static String humanWait(long ms) {
        long sec = Math.max(1, ms / 1000);
        if (sec >= 120 && sec % 60 == 0) return (sec / 60) + " 分钟";
        return sec + " 秒";
    }
}
