package com.lunaxu.habbitreminder;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.widget.*;
import java.lang.ref.WeakReference;
import java.time.*;

/** A single invitation, timed from confirmation of a completed main link. */
record ChainFollowUp(long id, long chainId, Chain.Moment completed, boolean notified) {
  static final int NOTICE = -4;
  static final String DISMISS = "chain.followUp.dismiss";
  private static final String ACCEPT = "chain.followUp.accept", CHANNEL = "chain_follow_up";
  private static final String TITLE = "再来一个计时？", YES = "默念，我当然愿意", NO = "先不了";
  private static final long DELAY = 10 * 60_000L;

  long remaining(Chain.Moment now) {
    return DELAY - now.since(completed);
  }

  long expiresAt(Chain.Moment now) {
    return expiresAt(now.wall() + remaining(now), ZoneId.systemDefault());
  }

  // Compare the due time, not the completion time. A late alarm must not cross a quiet
  // boundary or make a missed invitation reappear after a meal or overnight.
  static long expiresAt(long due, ZoneId zone) {
    ZonedDateTime local = Instant.ofEpochMilli(due).atZone(zone);
    int minute = Habit.minute(local.toLocalTime());
    int end;
    if (minute >= 7 * 60 && minute < 11 * 60 + 30) end = 11 * 60 + 30;
    else if (minute >= 13 * 60 && minute < 18 * 60 + 30) end = 18 * 60 + 30;
    else if (minute >= 19 * 60 && minute < 21 * 60 + 30) end = 21 * 60 + 30;
    else return 0;
    long quiet = Habit.millis(Habit.key(local.toLocalDate(), end), zone);
    return Math.min(quiet, due + DELAY);
  }

  // The foreground callback keeps the prompt punctual even without exact-alarm access.
  // All entry points, including ReminderReceiver, run on the main thread.
  private static WeakReference<Host> foreground = new WeakReference<>(null);

  static void watch(long delay) {
    Host host = foreground.get();
    if (host == null) return;
    host.ui.root.removeCallbacks(host);
    if (delay > 0) host.ui.root.postDelayed(host, delay);
  }

  static final class Host implements Runnable {
    private final Ui ui;
    private Sheet prompt;
    private final Runnable expire =
        () -> {
          if (prompt != null) prompt.dismiss();
        };

    Host(Ui ui) {
      this.ui = ui;
    }

    void resume() {
      foreground = new WeakReference<>(this);
      ChainFollowUp next = ui.db.chains.followUp();
      if (next == null) return;
      long left = next.remaining(Chain.Moment.now(ui));
      if (left > 0) watch(left);
      else run();
    }

    void pause() {
      if (foreground.get() == this) foreground.clear();
      ui.root.removeCallbacks(this);
      ui.root.removeCallbacks(expire);
      // Re-evaluate the local time on return, including after rotation or a locked screen.
      if (prompt != null && prompt.isShowing()) {
        prompt.setOnDismissListener(null);
        prompt.dismiss();
        prompt = null;
      }
    }

    @Override
    public void run() {
      if (foreground.get() == this) new ChainTimer(ui.r).sync();
    }

    private boolean fromNotification(long id) {
      return ui instanceof ChainActivity && ui.getIntent().getLongExtra("followUp", 0) == id;
    }

    boolean available(boolean silent, long id) {
      return !ui.isFinishing()
          && !(ui instanceof CaptureActivity)
          && !ui.getSystemService(KeyguardManager.class).isKeyguardLocked()
          && (!silent || fromNotification(id));
    }

    void offer(Chain chain, long id, long timeout) {
      if (prompt == null || !prompt.isShowing()) {
        if (ui.waitForSheet(this)) return;
        ui.r.nm.cancel(NOTICE);
        Runnable start =
            () -> {
              if (ui.db.chains.dismissFollowUp(id)) ChainActivity.start(ui, chain, 0, false);
            };
        if (fromNotification(id) && ACCEPT.equals(ui.getIntent().getAction())) {
          start.run();
          return;
        }
        prompt = ask(ui, chain, start);
        prompt.setOnDismissListener(
            ignored -> {
              ui.root.removeCallbacks(expire);
              ui.db.chains.dismissFollowUp(id);
              prompt = null;
            });
      }
      ui.root.removeCallbacks(expire);
      ui.root.postDelayed(expire, timeout);
    }
  }

  void deliver(Reminders r, Chain.Moment now) {
    long timeout = expiresAt(now) - now.wall();
    Chain chain = r.db.chains.find(chainId);
    Host host = foreground.get();
    if (timeout <= 0 || chain == null || chain.archived()) {
      r.db.chains.dismissFollowUp(id);
      r.nm.cancel(NOTICE);
      if (host != null && host.prompt != null) host.prompt.dismiss();
      return;
    }
    boolean silent = r.quiet(now.wall());
    if (host != null && host.available(silent, id)) host.offer(chain, id, timeout);
    else if (!notified && r.nm.areNotificationsEnabled()) post(r, chain, silent, timeout);
  }

  static Sheet ask(Ui ui, Chain chain, Runnable start) {
    Chain.Plan plan = chain.plan();
    return ui.sheet(
        TITLE,
        box -> {
          LinearLayout row = ui.put(box, ui.row());
          ui.pad(row, 2, 8);
          ui.add(row, ui.badge(plan.icon()), 44, 44, 0);
          ui.space(row, 12);
          LinearLayout words = ui.add(row, ui.column(), 0, Ui.W, 1);
          ui.put(words, ui.bold(ui.text(plan.name(), 17, ui.INK)));
          ui.space(words, 4);
          String next = "第 " + (chain.stats().streak() + 1) + " 环  ·  " + plan.minutes() + " 分钟";
          ui.put(words, ui.text(next, 14, ui.MUTED));
          if (!chain.next().isEmpty()) ui.hint(box, "下一步  " + chain.next());
          if (!plan.ritual().isEmpty()) ui.hint(box, "开始仪式  " + plan.ritual());
          ui.space(box, 14);
          TextView yes =
              ui.put(
                  box,
                  ui.primary(
                      YES,
                      () -> {
                        ui.closeSheet();
                        start.run();
                      }));
          yes.setMinHeight(ui.dp(64));
          yes.setTextSize(19);
          ui.space(box, 6);
          TextView no = ui.put(box, ui.action(NO, ui::closeSheet));
          no.setMinHeight(ui.dp(48));
          no.setTextColor(ui.MUTED);
        });
  }

  private void post(Reminders r, Chain chain, boolean silent, long timeout) {
    r.nm.createNotificationChannel(
        new NotificationChannel(CHANNEL, "链条休息后提醒", NotificationManager.IMPORTANCE_HIGH));
    Uri data = Uri.parse("keepit://chain/follow-up/" + id);
    Intent open = ChainActivity.intent(r.c, chainId).setData(data).putExtra("followUp", id);
    PendingIntent accept =
        PendingIntent.getActivity(
            r.c, 0, new Intent(open).setAction(ACCEPT), PendingIntent.FLAG_IMMUTABLE);
    Intent close =
        new Intent(r.c, ReminderReceiver.class)
            .setAction(DISMISS)
            .setData(data)
            .putExtra("session", id);
    PendingIntent dismiss = PendingIntent.getBroadcast(r.c, 0, close, PendingIntent.FLAG_IMMUTABLE);
    Chain.Plan plan = chain.plan();
    String body = plan.name() + "  ·  " + plan.minutes() + " 分钟";
    if (!plan.ritual().isEmpty()) body += "\n开始仪式  " + plan.ritual();
    Notification note =
        new Notification.Builder(r.c, silent ? Reminders.SILENT : CHANNEL)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(TITLE)
            .setContentText(body)
            .setStyle(new Notification.BigTextStyle().bigText(body))
            .setContentIntent(PendingIntent.getActivity(r.c, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .addAction(new Notification.Action.Builder(null, YES, accept).build())
            .addAction(new Notification.Action.Builder(null, NO, dismiss).build())
            .setDeleteIntent(dismiss)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setTimeoutAfter(timeout)
            .setAutoCancel(true)
            .build();
    try {
      r.nm.notify(NOTICE, note);
      r.db.chains.markNotified(id);
    } catch (SecurityException ignored) {
      // If permission was revoked, the in-app prompt is still available on resume.
    }
  }
}
