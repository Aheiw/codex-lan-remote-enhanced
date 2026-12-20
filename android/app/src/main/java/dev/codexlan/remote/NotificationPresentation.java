package dev.codexlan.remote;

import android.app.NotificationChannel;
import android.app.NotificationManager;

/** Shared labels for the notification settings screen and its system-channel links. */
final class NotificationPresentation {
    enum Reminder {
        COMPLETED("任务完成", "completed"),
        FAILED("任务失败", "failed"),
        APPROVAL("需要审批", "approval"),
        CONNECTED("连接成功", "connected");

        final String title;
        final String key;
        Reminder(String title, String key) {
            this.title = title;
            this.key = key;
        }

        String channel(String resultChannel) {
            if (this == APPROVAL) return "chat_approval";
            if (this == CONNECTED) return "chat_connected";
            return resultChannel;
        }

        static Reminder result(String status) {
            return "completed".equals(status) ? COMPLETED : FAILED;
        }
    }

    static final class ChannelSpec {
        final String id;
        final String title;

        ChannelSpec(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    private NotificationPresentation() {}

    static ChannelSpec[] channels(String resultChannel) {
        return new ChannelSpec[]{
            new ChannelSpec("chat_connection", "后台同步运行提示"),
            new ChannelSpec("chat_connected", "连接成功提醒"),
            new ChannelSpec("chat_approval", "需要审批"),
            new ChannelSpec(resultChannel, "任务完成或失败"),
            new ChannelSpec("easytier", "EasyTier 运行提示"),
            new ChannelSpec("natpierce", "皎月连连接状态")
        };
    }

    static String appStatus(boolean enabled) {
        return enabled ? "已开启" : "已关闭";
    }

    static String channelStatus(boolean appEnabled, boolean exists, int importance) {
        if (!appEnabled) return "应用通知已关闭";
        if (!exists) return "尚未创建";
        if (importance == NotificationManager.IMPORTANCE_NONE) return "已关闭";
        if (importance == NotificationManager.IMPORTANCE_LOW) return "静默";
        return "提醒";
    }

    static String summary(boolean appEnabled, int created, int visible, int total) {
        if (!appEnabled) return "应用通知权限已关闭；下方类别即使开启也不会显示。";
        return "应用通知已开启 · " + visible + "/" + created + " 个已创建类别未关闭，共 " + total + " 类";
    }

    static String channelStatus(boolean appEnabled, NotificationChannel channel) {
        return channelStatus(
            appEnabled,
            channel != null,
            channel == null ? NotificationManager.IMPORTANCE_NONE : channel.getImportance()
        );
    }
}
