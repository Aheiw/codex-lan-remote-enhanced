package dev.codexlan.remote;

import android.app.NotificationManager;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class NotificationPresentationTest {
    @Test public void resultPreferencesAreIndependentAndRespectTheExistingSystemChannel() {
        NotificationPresentation.Reminder success = NotificationPresentation.Reminder.result("completed");
        NotificationPresentation.Reminder failure = NotificationPresentation.Reminder.result("failed");
        assertEquals("completed", success.key);
        assertEquals("failed", failure.key);
        assertEquals(failure, NotificationPresentation.Reminder.result("interrupted"));
        assertEquals("chat_result", success.channel("chat_result"));
        assertEquals("chat_result_alerts", failure.channel("chat_result_alerts"));
        assertEquals("chat_approval", NotificationPresentation.Reminder.APPROVAL.channel("chat_result"));
        assertEquals("chat_connected", NotificationPresentation.Reminder.CONNECTED.channel("chat_result"));
    }

    @Test public void channelListIncludesEveryConnectionAndChatCategory() {
        NotificationPresentation.ChannelSpec[] channels =
            NotificationPresentation.channels("chat_result_alerts");

        assertEquals(6, channels.length);
        assertEquals("chat_connection", channels[0].id);
        assertEquals("chat_connected", channels[1].id);
        assertEquals("chat_approval", channels[2].id);
        assertEquals("chat_result_alerts", channels[3].id);
        assertEquals("easytier", channels[4].id);
        assertEquals("natpierce", channels[5].id);
    }

    @Test public void statusDistinguishesPermissionChannelAndImportance() {
        assertEquals("应用通知已关闭", NotificationPresentation.channelStatus(false, true, NotificationManager.IMPORTANCE_HIGH));
        assertEquals("尚未创建", NotificationPresentation.channelStatus(true, false, NotificationManager.IMPORTANCE_NONE));
        assertEquals("已关闭", NotificationPresentation.channelStatus(true, true, NotificationManager.IMPORTANCE_NONE));
        assertEquals("静默", NotificationPresentation.channelStatus(true, true, NotificationManager.IMPORTANCE_LOW));
        assertEquals("提醒", NotificationPresentation.channelStatus(true, true, NotificationManager.IMPORTANCE_DEFAULT));
    }

    @Test public void summaryExplainsWhenPermissionIsOffOrCategoriesAreAvailable() {
        assertEquals(
            "应用通知权限已关闭；下方类别即使开启也不会显示。",
            NotificationPresentation.summary(false, 3, 2, 6)
        );
        assertEquals(
            "应用通知已开启 · 4/5 个已创建类别未关闭，共 6 类",
            NotificationPresentation.summary(true, 5, 4, 6)
        );
    }
}
