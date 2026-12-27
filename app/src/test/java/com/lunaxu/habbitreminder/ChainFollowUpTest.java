package com.lunaxu.habbitreminder;

import static com.lunaxu.habbitreminder.InteractionTest.*;
import static org.junit.Assert.*;

import android.app.*;
import android.content.*;
import android.os.*;
import android.provider.Settings;
import android.widget.TextView;
import java.time.*;
import java.util.TimeZone;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
public class ChainFollowUpTest {
  private Application app;
  private Reminders r;
  private ChainStore store;
  private long id;
  private TimeZone original;

  @Before
  public void setup() {
    // Keep UI tests in the morning irrespective of the build machine's wall clock.
    original = TimeZone.getDefault();
    setLocalHour(9);
    app = RuntimeEnvironment.getApplication();
    Settings.Global.putInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, 7);
    r = TestData.reset(app);
    store = r.db.chains;
    id = store.save(0, new Chain.Plan("晨读", 1, "", 25, "翻开书", 0));
  }

  @After
  public void restoreTimeZone() {
    TimeZone.setDefault(original);
  }

  private void setLocalHour(int localHour) {
    int hour = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(ZoneOffset.UTC).getHour();
    int offset = Math.floorMod(localHour - hour + 12, 24) - 12;
    TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.ofHours(offset)));
  }

  private ActivityController<ChainActivity> complete() {
    Chain.Moment now = Chain.Moment.now(app);
    Chain.Moment start = new Chain.Moment(now.wall() - 30 * 60000, 0, now.boot() - 1);
    assertTrue(store.start(store.find(id), false, 0, start, ""));
    var page =
        Robolectric.buildActivity(ChainActivity.class, ChainActivity.intent(app, id)).setup();
    assertNull(store.followUp());
    click(page.get().root, "确认完成  ·  接上 #1");
    assertNotNull(store.followUp());
    return page;
  }

  private void advance(long millis) {
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
  }

  private Notification notice() {
    return Shadows.shadowOf(r.nm).getNotification(ChainFollowUp.NOTICE);
  }

  @Test
  public void windowsUseLocalTimeAndEndExactlyAtTheNextQuietBoundary() {
    ZoneId zone = ZoneId.of("Asia/Shanghai");
    long midnight = LocalDate.of(2026, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli();
    for (int minute = 0; minute < 1440; minute++) {
      boolean quiet =
          Habit.quiet(minute, 690, 780)
              || Habit.quiet(minute, 1110, 1140)
              || Habit.quiet(minute, 1290, 420);
      long due = midnight + minute * 60000L;
      assertEquals(Habit.clock(minute), !quiet, ChainFollowUp.expiresAt(due, zone) > due);
    }
    for (int minute : new int[] {690, 1110, 1290}) {
      long start = midnight + minute * 60000L;
      assertEquals(start, ChainFollowUp.expiresAt(start - 1, zone));
      assertEquals(0, ChainFollowUp.expiresAt(start, zone));
    }
  }

  @Test
  public void foregroundAsksOnceTenMinutesAfterConfirmationAndStartsTheSameChain() {
    ShadowAlarmManager.setCanScheduleExactAlarms(false);
    var page = complete();
    long due = store.followUp().completed().elapsed() + 600000;
    assertEquals(due, Shadows.shadowOf(r.am).peekNextScheduledAlarm().getTriggerAtMs());
    advance(due - SystemClock.elapsedRealtime() - 1);
    assertNull(ShadowDialog.getLatestDialog());
    advance(1);
    assertNotNull(named(dialog(), "再来一个计时？"));
    assertNotNull(named(dialog(), "晨读"));
    assertNotNull(named(dialog(), "开始仪式  翻开书"));
    TextView yes = (TextView) named(dialog(), "默念，我当然愿意");
    TextView no = (TextView) named(dialog(), "先不了");
    assertTrue(yes.getMinHeight() > no.getMinHeight());
    assertTrue(yes.getTextSize() > no.getTextSize());
    assertNull(store.session());
    assertNull(notice());
    Dialog first = ShadowDialog.getLatestDialog();
    new ReminderReceiver().onReceive(app, new Intent(ChainTimer.BACKUP));
    assertSame(first, ShadowDialog.getLatestDialog());
    click(dialog(), "默念，我当然愿意");
    assertFalse(first.isShowing());
    assertNull(store.followUp());
    assertEquals(id, store.session().chainId());
    assertEquals(25 * 60000L, store.session().budget());
    assertEquals(1, store.find(id).stats().links());
    assertNotNull(named(page.get().root, "专注中"));
  }

  @Test
  public void changingScreensPreservesTheDeadlineAndDecliningIsFinal() {
    var page = complete();
    advance(300000);
    page.pause().stop().destroy();
    var home = Robolectric.buildActivity(MainActivity.class).setup();
    advance(300000);
    assertNotNull(named(dialog(), "晨读"));
    click(dialog(), "先不了");
    advance(1);
    assertNull(store.followUp());
    home.recreate();
    r.restore(false);
    assertFalse(ShadowDialog.getLatestDialog().isShowing());
    assertNull(store.session());
    assertNull(notice());
  }

  @Test
  public void acceptingFromAnotherChainOpensTheCompletedChain() {
    complete().pause().stop();
    long other = store.save(0, Chain.example(0));
    var page =
        Robolectric.buildActivity(ChainActivity.class, ChainActivity.intent(app, other)).setup();
    advance(600000);
    click(dialog(), "默念，我当然愿意");
    assertEquals(id, store.session().chainId());
    assertEquals(id, Shadows.shadowOf(page.get()).getNextStartedActivity().getLongExtra("id", 0));
  }

  @Test
  public void anotherSheetIsNotReplacedAndOutsideDismissalDoesNotRepeat() {
    ChainActivity page = complete().get();
    click(page.root, "更多操作");
    advance(600000);
    assertNotNull(named(dialog(), "归档链条"));
    ShadowDialog.getLatestDialog().dismiss();
    advance(1);
    assertNotNull(named(dialog(), "默念，我当然愿意"));
    ShadowDialog.getLatestDialog().cancel();
    advance(1);
    assertNull(store.followUp());
    assertNull(store.session());
  }

  @Test
  public void backgroundAlarmPostsOnceAndOpeningTheNotificationStillRequiresConsent() {
    ShadowAlarmManager.setCanScheduleExactAlarms(true);
    complete().pause().stop().destroy();
    assertEquals(2, Shadows.shadowOf(r.am).getScheduledAlarms().size());
    ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(10));
    new ReminderReceiver().onReceive(app, new Intent(ChainTimer.TICK));
    Notification invitation = notice();
    assertNotNull(invitation);
    assertNull(invitation.fullScreenIntent);
    assertNull(store.session());
    assertTrue(store.followUp().notified());
    new ReminderReceiver().onReceive(app, new Intent(ChainTimer.BACKUP));
    assertSame(invitation, notice());
    Intent tap = Shadows.shadowOf(invitation.contentIntent).getSavedIntent();
    assertEquals(id, tap.getLongExtra("id", 0));
    Robolectric.buildActivity(ChainActivity.class, tap).setup();
    assertNull(notice());
    assertNull(store.session());
    click(dialog(), "默念，我当然愿意");
    assertEquals(id, store.session().chainId());
  }

  @Test
  public void notificationConsentIsSpecificToOneCompletion() {
    complete().pause().stop().destroy();
    ShadowSystemClock.advanceBy(Duration.ofMinutes(10));
    new ChainTimer(r).sync();
    Notification n = notice();
    assertEquals("默念，我当然愿意", n.actions[0].title);
    assertEquals("先不了", n.actions[1].title);
    Intent accept = Shadows.shadowOf(n.actions[0].actionIntent).getSavedIntent();
    var page = Robolectric.buildActivity(ChainActivity.class, accept).setup();
    assertEquals(id, store.session().chainId());
    assertNull(notice());
    assertNull(store.followUp());
    assertNull(ShadowDialog.getLatestDialog());
    long session = store.session().id();
    page.recreate();
    assertEquals(session, store.session().id());
    assertTrue(store.finish(store.session(), false, Chain.Moment.now(app), ""));
    page.recreate();
    assertNull(store.session());
  }

  @Test
  public void rotationPreservesAnUnansweredInvitationButReturningLateDoesNot() {
    var page = complete();
    advance(600000);
    assertNotNull(named(dialog(), "再来一个计时？"));
    page.recreate();
    assertNotNull(named(dialog(), "默念，我当然愿意"));
    page.pause().stop();
    ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(12));
    page.restart().start().resume();
    assertFalse(ShadowDialog.getLatestDialog().isShowing());
    assertNull(store.followUp());
    assertNull(store.session());
  }

  @Test
  public void changingTimeZoneRechecksQuietHoursWithoutRestartingTheBreak() {
    complete();
    long deadline = store.followUp().completed().elapsed() + 600000;
    ReminderReceiver receiver = new ReminderReceiver();
    Intent changed = new Intent(Intent.ACTION_TIMEZONE_CHANGED);
    setLocalHour(23);
    receiver.onReceive(app, changed);
    assertTrue(Shadows.shadowOf(r.am).getScheduledAlarms().isEmpty());
    advance(300000);
    setLocalHour(9);
    receiver.onReceive(app, changed);
    assertEquals(deadline, Shadows.shadowOf(r.am).peekNextScheduledAlarm().getTriggerAtMs());
    setLocalHour(23);
    advance(300000);
    assertNull(ShadowDialog.getLatestDialog());
    assertNull(notice());
    assertNull(store.followUp());
  }

  @Test
  public void lateDeliveryCannotCrossIntoQuietHours() {
    complete().pause().stop().destroy();
    ChainFollowUp pending = store.followUp();
    Chain.Moment end = pending.completed();
    long noon = LocalDate.now().atTime(12, 0).atZone(r.zone).toInstant().toEpochMilli();
    // A reminder due at 11:29 is already stale if the receiver wakes up at 11:31.
    pending.deliver(r, new Chain.Moment(noon - 29 * 60000L, end.elapsed() + 720000, end.boot()));
    assertNull(store.followUp());
    assertNull(notice());
  }

  @Test
  public void aQuietReminderIsDroppedEvenIfTheAlarmFiresAfterLunch() {
    complete().pause().stop().destroy();
    ChainFollowUp pending = store.followUp();
    Chain.Moment end = pending.completed();
    long afterLunch = LocalDate.now().atTime(13, 1).atZone(r.zone).toInstant().toEpochMilli();
    // The scheduled invitation was at 12:59.
    pending.deliver(r, new Chain.Moment(afterLunch, end.elapsed() + 720000, end.boot()));
    assertNull(store.followUp());
    assertNull(notice());
  }

  @Test
  public void theInAppPromptDoesNotRequireNotificationPermission() {
    Shadows.shadowOf(r.nm).setNotificationsEnabled(false);
    complete();
    advance(600000);
    assertNotNull(named(dialog(), "默念，我当然愿意"));
    assertNull(notice());
  }

  @Test
  public void swipingNotificationAwaySuppressesThePrompt() {
    complete().pause().stop().destroy();
    ShadowSystemClock.advanceBy(Duration.ofMinutes(10));
    new ChainTimer(r).sync();
    Intent dismiss = Shadows.shadowOf(notice().deleteIntent).getSavedIntent();
    new ReminderReceiver().onReceive(app, dismiss);
    assertNull(notice());
    assertNull(store.followUp());
    Robolectric.buildActivity(MainActivity.class).setup();
    assertNull(ShadowDialog.getLatestDialog());
    assertNull(store.session());
  }

  @Test
  public void manualStartDuringTheBreakCancelsTheOldAlarmAndPrompt() {
    complete();
    long other = store.save(0, Chain.example(0));
    assertTrue(store.start(store.find(other), false, 0, Chain.Moment.now(app), ""));
    new ChainTimer(r).sync();
    assertNull(store.followUp());
    advance(600000);
    assertNull(ShadowDialog.getLatestDialog());
    assertNull(notice());
    assertEquals(other, store.session().chainId());
  }
}
