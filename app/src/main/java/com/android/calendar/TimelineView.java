/*
 * Etar Extended: Timeline view.
 *
 * A continuous calendar grid:
 *  - scroll left/right smoothly through days and weeks (no page jumps)
 *  - pinch sideways (fingers side by side) to show any number of days, e.g. 3.5
 *  - pinch up/down (fingers above each other) to make the hours taller or shorter
 *  - start time top left and end time bottom left of every event
 *  - red "now" line with the current time in the hours column
 *  - tap an event to open it, long-press an empty spot to create an event there
 */
package com.android.calendar;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract.Attendees;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.format.DateUtils;
import android.text.style.StyleSpan;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;

import com.android.calendar.calendarcommon2.Time;
import com.android.calendar.theme.DynamicThemeKt;

import ws.xsoh.etar.R;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

public class TimelineView extends View {

    /** Told when the month in the middle of the screen changes (for the toolbar title). */
    public interface Listener {
        void onCenterDayChanged(long centerDayMillis);

        void onEventClicked(Event event);

        void onEmptySlotLongPressed(long startMillis);
    }

    private static final String PREFS = "etar_extended_timeline";
    private static final String PREF_VISIBLE_DAYS = "visible_days";
    private static final String PREF_HOUR_HEIGHT_DP = "hour_height_dp";

    private static final float MIN_VISIBLE_DAYS = 1f;
    private static final float MAX_VISIBLE_DAYS = 14f;
    private static final float DEFAULT_VISIBLE_DAYS = 3.5f;
    private static final float MIN_HOUR_HEIGHT_DP = 24f;
    private static final float MAX_HOUR_HEIGHT_DP = 480f;
    private static final float DEFAULT_HOUR_HEIGHT_DP = 64f;

    /** How many days are loaded at once, and how close to the edge we get before reloading. */
    private static final int LOAD_WINDOW_DAYS = 63;
    private static final int RELOAD_MARGIN_DAYS = 10;
    private static final int MAX_ALLDAY_ROWS = 3;

    private final float mDensity;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final EventLoader mEventLoader;
    private Listener mListener;

    // --- position and zoom ---
    /** Julian day (with fraction) at the left edge of the grid. */
    private double mDayPos;
    private float mVisibleDays;
    private float mHourHeight;   // px
    private float mScrollY;      // px from 00:00 to the top of the visible grid

    // --- layout sizes (px) ---
    private final float mHoursWidth;
    private final float mHeaderHeight;
    private final float mAllDayRowHeight;
    private float mAllDayHeight;

    // --- data ---
    private String mTimeZone;
    private final Time mTime = new Time();
    private int mLoadedStartDay = Integer.MIN_VALUE;
    private int mLoadedNumDays = 0;
    private int mPendingStartDay = Integer.MIN_VALUE;
    private final HashMap<Integer, ArrayList<Segment>> mSegmentsByDay = new HashMap<>();
    private final ArrayList<AllDayBar> mAllDayBars = new ArrayList<>();
    private int mAllDayRows = 0;
    private int mLastReportedCenterDay = Integer.MIN_VALUE;

    // --- drawing ---
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mEventTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mSmallTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRectF = new RectF();
    private final int mBgColor;
    private final int mHourBgColor;
    private final int mHourLabelColor;
    private final int mGridLineColor;
    private final int mGridLineVerticalColor;
    private final int mEventTextColor;
    private final int mTodayColor;
    private final int mHeaderTextColor;
    private static final int NOW_COLOR = 0xFFFF0000;

    // --- gestures ---
    private final GestureDetector mGestureDetector;
    private final ScaleGestureDetector mScaleDetector;
    private final OverScroller mScroller;
    private static final int AXIS_NONE = 0;
    private static final int AXIS_X = 1;
    private static final int AXIS_Y = 2;
    private int mScrollAxis = AXIS_NONE;
    private boolean mScaling = false;
    private boolean mScaleHorizontal = false;
    private float mScaleStartSpan;
    private float mScaleStartVisibleDays;
    private float mScaleStartHourHeight;
    private double mFlingBaseDay;
    private boolean mFlingX;

    // Pulling past 24:00 (or above 00:00) moves every column one day forward (or back)
    private static final float DAY_SWITCH_PULL_DP = 90f;
    private float mDayOverpull = 0;
    private boolean mDaySwitchTriggered = false;
    private ValueAnimator mDayAnimator;

    private final Runnable mMinuteTick = new Runnable() {
        @Override
        public void run() {
            invalidate();
            long now = System.currentTimeMillis();
            mHandler.postDelayed(this, 60000 - (now % 60000));
        }
    };

    private final Runnable mTzUpdater = new Runnable() {
        @Override
        public void run() {
            mTimeZone = Utils.getTimeZone(getContext(), this);
            mTime.switchTimezone(mTimeZone);
            reload(true);
        }
    };

    /** One timed event (or the part of it that falls on one day). */
    private static class Segment {
        Event event;
        int startMinute;
        int endMinute;
        int column;
        int columns = 1;
        StaticLayout layout;
        int layoutWidth = -1;
        boolean layoutCompact;
    }

    /** One all-day event bar in the strip under the day header. */
    private static class AllDayBar {
        Event event;
        int startDay;
        int endDay;
        int row;
    }

    public TimelineView(Context context, EventLoader eventLoader) {
        super(context);
        mEventLoader = eventLoader;
        mDensity = getResources().getDisplayMetrics().density;

        mHoursWidth = 52 * mDensity;
        mHeaderHeight = 44 * mDensity;
        mAllDayRowHeight = 22 * mDensity;

        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mVisibleDays = clamp(prefs.getFloat(PREF_VISIBLE_DAYS, DEFAULT_VISIBLE_DAYS),
                MIN_VISIBLE_DAYS, MAX_VISIBLE_DAYS);
        mHourHeight = clamp(prefs.getFloat(PREF_HOUR_HEIGHT_DP, DEFAULT_HOUR_HEIGHT_DP),
                MIN_HOUR_HEIGHT_DP, MAX_HOUR_HEIGHT_DP) * mDensity;

        mBgColor = DynamicThemeKt.getColor(context, "calendar_future_bg_color");
        mHourBgColor = DynamicThemeKt.getColor(context, "calendar_hour_background");
        mHourLabelColor = DynamicThemeKt.getColor(context, "calendar_hour_label");
        mGridLineColor = DynamicThemeKt.getColor(context, "calendar_grid_line_inner_horizontal_color");
        mGridLineVerticalColor = DynamicThemeKt.getColor(context, "calendar_grid_line_inner_vertical_color");
        mEventTextColor = DynamicThemeKt.getColor(context, "calendar_event_text_color");
        mTodayColor = DynamicThemeKt.getColor(context, "week_today");
        mHeaderTextColor = DynamicThemeKt.getColor(context, "calendar_date_banner_text_color");

        mEventTextPaint.setTextSize(12 * mDensity);
        mSmallTextPaint.setTextSize(12 * mDensity);

        mTimeZone = Utils.getTimeZone(context, mTzUpdater);
        mTime.switchTimezone(mTimeZone);

        mScroller = new OverScroller(context);
        mGestureDetector = new GestureDetector(context, new GestureListener());
        mScaleDetector = new ScaleGestureDetector(context, new ScaleListener());

        goToToday();
    }

    public void setListener(Listener listener) {
        mListener = listener;
        mLastReportedCenterDay = Integer.MIN_VALUE;
        reportCenterDay();
    }

    // ------------------------------------------------------------------
    // Public controls
    // ------------------------------------------------------------------

    /** Puts today at the left edge and scrolls so the current hour is near the top. */
    public void goToToday() {
        mScroller.forceFinished(true);
        long now = System.currentTimeMillis();
        mTime.set(now);
        int today = Time.getJulianDay(now, mTime.getGmtOffset());
        mDayPos = today;
        float nowY = (mTime.getHour() + mTime.getMinute() / 60f) * mHourHeight;
        mScrollY = Math.max(0, nowY - mHourHeight * 1.5f);
        clampScrollY();
        reload(false);
        reportCenterDay();
        invalidate();
    }

    public void onResume() {
        reload(true);
        mHandler.removeCallbacks(mMinuteTick);
        mHandler.post(mMinuteTick);
    }

    public void onPause() {
        mHandler.removeCallbacks(mMinuteTick);
        savePrefs();
    }

    /** Forces a reload of the events (e.g. after the calendar changed). */
    public void reload(boolean force) {
        int first = (int) Math.floor(mDayPos);
        int last = (int) Math.ceil(mDayPos + mVisibleDays);
        boolean inside = first - RELOAD_MARGIN_DAYS >= mLoadedStartDay
                && last + RELOAD_MARGIN_DAYS <= mLoadedStartDay + mLoadedNumDays;
        if (inside && !force) {
            return;
        }
        int center = (first + last) / 2;
        final int start = center - LOAD_WINDOW_DAYS / 2;
        if (!force && start == mPendingStartDay) {
            return; // already loading this window
        }
        mPendingStartDay = start;
        final ArrayList<Event> events = new ArrayList<>();
        mEventLoader.loadEventsInBackground(LOAD_WINDOW_DAYS, events, start, new Runnable() {
            @Override
            public void run() {
                mLoadedStartDay = start;
                mLoadedNumDays = LOAD_WINDOW_DAYS;
                mPendingStartDay = Integer.MIN_VALUE;
                setEvents(events);
            }
        }, new Runnable() {
            @Override
            public void run() {
                mPendingStartDay = Integer.MIN_VALUE;
            }
        });
    }

    private void savePrefs() {
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putFloat(PREF_VISIBLE_DAYS, mVisibleDays)
                .putFloat(PREF_HOUR_HEIGHT_DP, mHourHeight / mDensity)
                .apply();
    }

    // ------------------------------------------------------------------
    // Event layout (done once per load, not every frame)
    // ------------------------------------------------------------------

    private void setEvents(List<Event> events) {
        mSegmentsByDay.clear();
        mAllDayBars.clear();

        for (Event e : events) {
            if (e.drawAsAllday()) {
                AllDayBar bar = new AllDayBar();
                bar.event = e;
                bar.startDay = e.startDay;
                bar.endDay = Math.max(e.startDay, e.endDay);
                mAllDayBars.add(bar);
                continue;
            }
            for (int day = e.startDay; day <= e.endDay; day++) {
                Segment s = new Segment();
                s.event = e;
                s.startMinute = (day == e.startDay) ? e.startTime : 0;
                s.endMinute = (day == e.endDay) ? e.endTime : 24 * 60;
                if (s.endMinute <= s.startMinute) {
                    if (day == e.endDay && day != e.startDay) {
                        continue; // ends exactly at midnight: nothing to draw on this day
                    }
                    s.endMinute = Math.min(24 * 60, s.startMinute + 15);
                }
                ArrayList<Segment> list = mSegmentsByDay.get(day);
                if (list == null) {
                    list = new ArrayList<>();
                    mSegmentsByDay.put(day, list);
                }
                list.add(s);
            }
        }

        // Side-by-side columns for overlapping events
        for (ArrayList<Segment> list : mSegmentsByDay.values()) {
            layoutColumns(list);
        }

        // Rows for all-day bars
        Collections.sort(mAllDayBars, (a, b) -> {
            if (a.startDay != b.startDay) return Integer.compare(a.startDay, b.startDay);
            return Integer.compare(b.endDay - b.startDay, a.endDay - a.startDay);
        });
        ArrayList<Integer> rowEnds = new ArrayList<>();
        for (AllDayBar bar : mAllDayBars) {
            int row = 0;
            while (row < rowEnds.size() && rowEnds.get(row) >= bar.startDay) {
                row++;
            }
            if (row == rowEnds.size()) {
                rowEnds.add(bar.endDay);
            } else {
                rowEnds.set(row, bar.endDay);
            }
            bar.row = row;
        }
        mAllDayRows = Math.min(rowEnds.size(), MAX_ALLDAY_ROWS);
        mAllDayHeight = mAllDayRows == 0 ? 0 : mAllDayRows * mAllDayRowHeight + 4 * mDensity;
        clampScrollY();
        invalidate();
    }

    private static void layoutColumns(ArrayList<Segment> list) {
        Collections.sort(list, (a, b) -> {
            if (a.startMinute != b.startMinute) return Integer.compare(a.startMinute, b.startMinute);
            return Integer.compare(b.endMinute, a.endMinute);
        });
        // Walk through groups of events that overlap each other (clusters)
        int i = 0;
        while (i < list.size()) {
            int clusterEnd = list.get(i).endMinute;
            int j = i;
            ArrayList<Integer> colEnds = new ArrayList<>();
            while (j < list.size() && (j == i || list.get(j).startMinute < clusterEnd)) {
                Segment s = list.get(j);
                int col = 0;
                while (col < colEnds.size() && colEnds.get(col) > s.startMinute) {
                    col++;
                }
                if (col == colEnds.size()) {
                    colEnds.add(s.endMinute);
                } else {
                    colEnds.set(col, s.endMinute);
                }
                s.column = col;
                clusterEnd = Math.max(clusterEnd, s.endMinute);
                j++;
            }
            for (int k = i; k < j; k++) {
                list.get(k).columns = colEnds.size();
            }
            i = j;
        }
    }

    // ------------------------------------------------------------------
    // Geometry helpers
    // ------------------------------------------------------------------

    private float gridTop() {
        return mHeaderHeight + mAllDayHeight;
    }

    private float gridHeight() {
        return Math.max(1, getHeight() - gridTop());
    }

    private float dayWidth() {
        return Math.max(1, (getWidth() - mHoursWidth) / mVisibleDays);
    }

    private float xForDay(double day) {
        return (float) (mHoursWidth + (day - mDayPos) * dayWidth());
    }

    private float yForMinute(float minute) {
        return gridTop() + minute / 60f * mHourHeight - mScrollY;
    }

    private void clampScrollY() {
        float max = Math.max(0, 24 * mHourHeight - gridHeight());
        mScrollY = clamp(mScrollY, 0, max);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private int todayJulianDay() {
        long now = System.currentTimeMillis();
        mTime.set(now);
        return Time.getJulianDay(now, mTime.getGmtOffset());
    }

    private String formatTime(long millis) {
        int flags = DateUtils.FORMAT_SHOW_TIME;
        if (DateFormat.is24HourFormat(getContext())) {
            flags |= DateUtils.FORMAT_24HOUR;
        }
        return Utils.formatDateRange(getContext(), millis, millis, flags);
    }

    private long millisForDayMinute(int julianDay, int minute) {
        Time t = new Time(mTimeZone);
        t.setJulianDay(julianDay);
        t.setHour(minute / 60);
        t.setMinute(minute % 60);
        t.setSecond(0);
        return t.normalize();
    }

    private void reportCenterDay() {
        int center = (int) Math.floor(mDayPos + mVisibleDays / 2);
        if (center != mLastReportedCenterDay && mListener != null) {
            mLastReportedCenterDay = center;
            mListener.onCenterDayChanged(millisForDayMinute(center, 12 * 60));
        }
    }

    /** Called whenever the horizontal position or zoom changed. */
    private void onHorizontalChanged() {
        reload(false);
        reportCenterDay();
    }

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        clampScrollY();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int width = getWidth();
        final int height = getHeight();
        final float dayW = dayWidth();
        final float top = gridTop();
        final int firstDay = (int) Math.floor(mDayPos);
        final int lastDay = (int) Math.ceil(mDayPos + mVisibleDays);
        final int today = todayJulianDay();
        final int nowMinute = mTime.getHour() * 60 + mTime.getMinute();

        // Backgrounds
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(mBgColor);
        canvas.drawRect(0, 0, width, height, mPaint);
        mPaint.setColor(mHourBgColor);
        canvas.drawRect(0, top, mHoursWidth, height, mPaint);

        // ---- Grid area (clipped) ----
        canvas.save();
        canvas.clipRect(mHoursWidth, top, width, height);

        // Hour lines
        mPaint.setColor(mGridLineColor);
        mPaint.setStrokeWidth(Math.max(1, mDensity * 0.5f));
        int firstHour = (int) Math.floor(mScrollY / mHourHeight);
        for (int hour = firstHour; hour <= 24; hour++) {
            float y = yForMinute(hour * 60);
            if (y > height) break;
            canvas.drawLine(mHoursWidth, y, width, y, mPaint);
        }
        // Day lines
        mPaint.setColor(mGridLineVerticalColor);
        for (int day = firstDay; day <= lastDay; day++) {
            float x = xForDay(day);
            canvas.drawLine(x, top, x, height, mPaint);
        }

        // Events
        for (int day = firstDay; day <= lastDay; day++) {
            ArrayList<Segment> list = mSegmentsByDay.get(day);
            if (list == null) continue;
            float dayLeft = xForDay(day);
            for (Segment s : list) {
                drawSegment(canvas, s, dayLeft, dayW, height);
            }
        }

        // Now line across today's column
        if (today >= firstDay && today <= lastDay) {
            float y = yForMinute(nowMinute);
            if (y >= top && y <= height) {
                float left = xForDay(today);
                mPaint.setColor(NOW_COLOR);
                mPaint.setStrokeWidth(2 * mDensity);
                canvas.drawLine(left, y, left + dayW, y, mPaint);
                canvas.drawCircle(left, y, 4 * mDensity, mPaint);
            }
        }
        canvas.restore();

        // ---- Hours column ----
        drawHours(canvas, top, height, today, nowMinute, firstDay, lastDay);

        // ---- Header and all-day strip ----
        drawHeader(canvas, firstDay, lastDay, dayW, today, width);

        // ---- "Next day" / "Previous day" hint while pulling past the end of the day ----
        drawDayPullHint(canvas, width, height);
    }

    private void drawSegment(Canvas canvas, Segment s, float dayLeft, float dayW, int height) {
        float colW = dayW / s.columns;
        float left = dayLeft + s.column * colW + 1 * mDensity;
        float right = dayLeft + (s.column + 1) * colW - 1 * mDensity;
        float top = yForMinute(s.startMinute) + 1 * mDensity;
        float bottom = yForMinute(s.endMinute) - 1 * mDensity;
        if (bottom < gridTop() || top > height || right - left < 2) return;
        if (bottom - top < 6 * mDensity) bottom = top + 6 * mDensity;

        Event e = s.event;
        boolean declined = e.selfAttendeeStatus == Attendees.ATTENDEE_STATUS_DECLINED;
        int color = Utils.getDisplayColorFromColor(getContext(), e.color);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(declined ? (color & 0x00FFFFFF) | 0x55000000 : color);
        mRectF.set(left, top, right, bottom);
        float radius = 4 * mDensity;
        canvas.drawRoundRect(mRectF, radius, radius, mPaint);

        // Text
        float pad = 3 * mDensity;
        int textW = (int) (right - left - 2 * pad);
        if (textW < 8 * mDensity) return;
        int textColor = Utils.getAdaptiveTextColor(getContext(), mEventTextColor, e.color);
        mEventTextPaint.setColor(textColor);
        float lineH = mEventTextPaint.getFontSpacing();
        float boxH = bottom - top - 2 * pad;
        boolean compact = boxH < 2 * lineH;

        if (s.layout == null || s.layoutWidth != textW || s.layoutCompact != compact) {
            SpannableStringBuilder b = new SpannableStringBuilder();
            if (!compact) {
                // Tall block: start time first (end time is drawn at the bottom left)
                b.append(formatTime(e.startMillis)).append("  ");
            }
            int titleStart = b.length();
            if (e.title != null) {
                b.append(e.title);
            }
            b.setSpan(new StyleSpan(Typeface.BOLD), titleStart, b.length(), 0);
            if (compact) {
                // Short block: the name comes first, the times after it
                b.append("  ").append(formatTime(e.startMillis))
                        .append(" \u2013 ").append(formatTime(e.endMillis));
            }
            if (e.location != null && e.location.length() > 0) {
                b.append("  ").append(e.location);
            }
            s.layout = StaticLayout.Builder.obtain(b, 0, b.length(), mEventTextPaint, textW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setMaxLines(Math.max(1, (int) (boxH / lineH) - (compact ? 0 : 1)))
                    .build();
            s.layoutWidth = textW;
            s.layoutCompact = compact;
        }

        canvas.save();
        canvas.clipRect(left, top, right, bottom);
        if (compact) {
            // Short block: keep the text centered between the top and bottom edge
            float textTop = top + (bottom - top - s.layout.getHeight()) / 2f;
            canvas.translate(left + pad, textTop);
        } else {
            canvas.translate(left + pad, top + pad);
        }
        s.layout.draw(canvas);
        canvas.restore();

        if (!compact) {
            mSmallTextPaint.setColor(textColor);
            mSmallTextPaint.setTypeface(Typeface.DEFAULT);
            canvas.save();
            canvas.clipRect(left, top, right, bottom);
            canvas.drawText(formatTime(e.endMillis), left + pad,
                    bottom - pad - mSmallTextPaint.descent(), mSmallTextPaint);
            canvas.restore();
        }
    }

    private void drawHours(Canvas canvas, float top, int height, int today, int nowMinute,
                           int firstDay, int lastDay) {
        canvas.save();
        canvas.clipRect(0, top, mHoursWidth, height);
        mSmallTextPaint.setColor(mHourLabelColor);
        mSmallTextPaint.setTypeface(Typeface.DEFAULT);
        float textH = mSmallTextPaint.getFontSpacing();
        int step = Math.max(1, (int) Math.ceil(textH * 1.4f / mHourHeight));
        boolean is24 = DateFormat.is24HourFormat(getContext());
        for (int hour = 0; hour < 24; hour += step) {
            float y = yForMinute(hour * 60);
            if (y < top - textH || y > height + textH) continue;
            String label;
            if (is24) {
                label = String.format(java.util.Locale.getDefault(), "%02d:00", hour);
            } else {
                int h12 = hour % 12 == 0 ? 12 : hour % 12;
                label = h12 + (hour < 12 ? " AM" : " PM");
            }
            float w = mSmallTextPaint.measureText(label);
            canvas.drawText(label, mHoursWidth - w - 6 * mDensity,
                    y + textH / 3f, mSmallTextPaint);
        }

        // Current time label on the now line (only while today is on screen)
        if (today >= firstDay && today <= lastDay) {
            float y = yForMinute(nowMinute);
            String text = formatTime(System.currentTimeMillis());
            mSmallTextPaint.setTypeface(Typeface.DEFAULT_BOLD);
            float tw = mSmallTextPaint.measureText(text);
            Paint.FontMetrics fm = mSmallTextPaint.getFontMetrics();
            float th = fm.descent - fm.ascent;
            float boxH = th * 1.4f;
            float boxW = Math.max(mHoursWidth - 4 * mDensity, tw + th * 0.6f);
            float boxTop = y - boxH / 2f;
            if (boxTop >= top && boxTop + boxH <= height) {
                mPaint.setStyle(Paint.Style.FILL);
                mPaint.setColor(NOW_COLOR);
                mRectF.set(2 * mDensity, boxTop, 2 * mDensity + boxW, boxTop + boxH);
                canvas.drawRoundRect(mRectF, boxH / 2f, boxH / 2f, mPaint);
                mSmallTextPaint.setColor(0xFFFFFFFF);
                canvas.drawText(text, mRectF.centerX() - tw / 2f,
                        boxTop + (boxH - th) / 2f - fm.ascent, mSmallTextPaint);
            }
            mSmallTextPaint.setTypeface(Typeface.DEFAULT);
        }
        canvas.restore();
    }

    private void drawHeader(Canvas canvas, int firstDay, int lastDay, float dayW, int today,
                            int width) {
        float headerBottom = mHeaderHeight + mAllDayHeight;
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(mHourBgColor);
        canvas.drawRect(0, 0, width, headerBottom, mPaint);

        canvas.save();
        canvas.clipRect(mHoursWidth, 0, width, headerBottom);
        Time t = new Time(mTimeZone);
        float nameSize = 11 * mDensity;
        float numSize = 17 * mDensity;
        for (int day = firstDay; day <= lastDay; day++) {
            float left = xForDay(day);
            float cx = left + dayW / 2f;
            t.setJulianDay(day);
            boolean isToday = day == today;
            String name = DateUtils.getDayOfWeekString(t.getWeekDay() + 1,
                    dayW < 40 * mDensity ? DateUtils.LENGTH_SHORTEST : DateUtils.LENGTH_SHORT);
            String num = String.valueOf(t.getDay());

            mSmallTextPaint.setTypeface(Typeface.DEFAULT);
            mSmallTextPaint.setTextSize(nameSize);
            mSmallTextPaint.setColor(isToday ? mTodayColor : mHeaderTextColor);
            canvas.drawText(name, cx - mSmallTextPaint.measureText(name) / 2f,
                    16 * mDensity, mSmallTextPaint);

            mSmallTextPaint.setTypeface(isToday ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            mSmallTextPaint.setTextSize(numSize);
            canvas.drawText(num, cx - mSmallTextPaint.measureText(num) / 2f,
                    37 * mDensity, mSmallTextPaint);

            // Thin separator line between days
            mPaint.setColor(mGridLineVerticalColor);
            mPaint.setStrokeWidth(Math.max(1, mDensity * 0.5f));
            canvas.drawLine(left, mHeaderHeight * 0.3f, left, headerBottom, mPaint);
        }
        mSmallTextPaint.setTextSize(12 * mDensity);
        mSmallTextPaint.setTypeface(Typeface.DEFAULT);

        // All-day bars
        for (AllDayBar bar : mAllDayBars) {
            if (bar.row >= MAX_ALLDAY_ROWS) continue;
            if (bar.endDay < firstDay || bar.startDay > lastDay) continue;
            float left = Math.max(xForDay(bar.startDay), mHoursWidth) + 1 * mDensity;
            float right = xForDay(bar.endDay + 1) - 1 * mDensity;
            float top = mHeaderHeight + bar.row * mAllDayRowHeight + 1 * mDensity;
            float bottom = top + mAllDayRowHeight - 2 * mDensity;
            if (right - left < 2) continue;
            int color = Utils.getDisplayColorFromColor(getContext(), bar.event.color);
            mPaint.setColor(color);
            mRectF.set(left, top, right, bottom);
            canvas.drawRoundRect(mRectF, 4 * mDensity, 4 * mDensity, mPaint);
            if (bar.event.title != null && right - left > 12 * mDensity) {
                mEventTextPaint.setColor(
                        Utils.getAdaptiveTextColor(getContext(), mEventTextColor, bar.event.color));
                CharSequence title = TextUtils.ellipsize(bar.event.title, mEventTextPaint,
                        right - left - 8 * mDensity, TextUtils.TruncateAt.END);
                Paint.FontMetrics fm = mEventTextPaint.getFontMetrics();
                float baseline = top + (bottom - top - (fm.descent - fm.ascent)) / 2f - fm.ascent;
                canvas.drawText(title, 0, title.length(), left + 4 * mDensity, baseline,
                        mEventTextPaint);
            }
        }
        canvas.restore();

        // Line under the header
        mPaint.setColor(mGridLineColor);
        mPaint.setStrokeWidth(Math.max(1, mDensity * 0.5f));
        canvas.drawLine(0, headerBottom, width, headerBottom, mPaint);
    }

    // ------------------------------------------------------------------
    // Touch
    // ------------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mScroller.forceFinished(true);
            mScrollAxis = AXIS_NONE;
            mDaySwitchTriggered = false;
            mDayOverpull = 0;
        }
        mScaleDetector.onTouchEvent(ev);
        if (!mScaling) {
            mGestureDetector.onTouchEvent(ev);
        }
        if (ev.getActionMasked() == MotionEvent.ACTION_UP
                || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            savePrefs();
            if (mDayOverpull != 0) {
                mDayOverpull = 0; // let go before the switch: snap back, stay on this day
                invalidate();
            }
        }
        return true;
    }

    @Override
    public void computeScroll() {
        if (mScroller.computeScrollOffset()) {
            if (mFlingX) {
                mDayPos = mFlingBaseDay + mScroller.getCurrX() / (double) dayWidth();
                onHorizontalChanged();
            } else {
                mScrollY = mScroller.getCurrY();
                clampScrollY();
            }
            postInvalidateOnAnimation();
        }
    }

    private class GestureListener extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
            if (mScaling || e2.getPointerCount() > 1) return true;
            if (mScrollAxis == AXIS_NONE) {
                mScrollAxis = Math.abs(dx) > Math.abs(dy) ? AXIS_X : AXIS_Y;
            }
            if (mScrollAxis == AXIS_X) {
                mDayPos += dx / dayWidth();
                onHorizontalChanged();
            } else if (!mDaySwitchTriggered) {
                mScrollY += dy;
                clampScrollY();
                handleDayOverpull(dy);
            }
            invalidate();
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
            if (mScaling || mDaySwitchTriggered) return true;
            mScroller.forceFinished(true);
            if (mScrollAxis == AXIS_X) {
                mFlingX = true;
                mFlingBaseDay = mDayPos;
                mScroller.fling(0, 0, (int) -vx, 0,
                        Integer.MIN_VALUE / 2, Integer.MAX_VALUE / 2, 0, 0);
            } else {
                mFlingX = false;
                int maxY = (int) Math.max(0, 24 * mHourHeight - gridHeight());
                mScroller.fling(0, (int) mScrollY, 0, (int) -vy, 0, 0, 0, maxY);
            }
            postInvalidateOnAnimation();
            return true;
        }

        @Override
        public boolean onSingleTapUp(MotionEvent e) {
            Event hit = findEventAt(e.getX(), e.getY());
            if (hit != null && mListener != null) {
                mListener.onEventClicked(hit);
            }
            return true;
        }

        @Override
        public void onLongPress(MotionEvent e) {
            if (mScaling || mListener == null) return;
            float x = e.getX();
            float y = e.getY();
            if (x < mHoursWidth || y < gridTop()) return;
            if (findEventAt(x, y) != null) return;
            int day = (int) Math.floor(mDayPos + (x - mHoursWidth) / dayWidth());
            float minute = (y - gridTop() + mScrollY) / mHourHeight * 60f;
            int rounded = Math.max(0, Math.min(24 * 60 - 15, (int) (minute / 15) * 15));
            mListener.onEmptySlotLongPressed(millisForDayMinute(day, rounded));
        }
    }

    private float maxScrollY() {
        return Math.max(0, 24 * mHourHeight - gridHeight());
    }

    /** Pulling on at the end (or start) of the day stays "stuck" a bit, then changes day. */
    private void handleDayOverpull(float dy) {
        float max = maxScrollY();
        boolean atBottom = mScrollY >= max - 0.5f;
        boolean atTop = mScrollY <= 0.5f;
        if (atBottom && (dy > 0 || mDayOverpull > 0)) {
            mDayOverpull = Math.max(0, mDayOverpull + dy);
        } else if (atTop && (dy < 0 || mDayOverpull < 0)) {
            mDayOverpull = Math.min(0, mDayOverpull + dy);
        } else {
            mDayOverpull = 0;
        }
        if (Math.abs(mDayOverpull) >= DAY_SWITCH_PULL_DP * mDensity) {
            switchDay(mDayOverpull > 0);
        }
    }

    /** Moves every column one day forward or back, with a short slide. */
    private void switchDay(boolean forward) {
        mDaySwitchTriggered = true;
        mDayOverpull = 0;
        mScroller.forceFinished(true);
        if (mDayAnimator != null) {
            mDayAnimator.cancel();
        }
        final double from = mDayPos;
        final double to = Math.round(mDayPos * 1000) / 1000.0 + (forward ? 1 : -1);
        mScrollY = forward ? 0 : maxScrollY();
        mDayAnimator = ValueAnimator.ofFloat(0f, 1f);
        mDayAnimator.setDuration(280);
        mDayAnimator.setInterpolator(new DecelerateInterpolator());
        mDayAnimator.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            mDayPos = from + (to - from) * f;
            onHorizontalChanged();
            invalidate();
        });
        mDayAnimator.start();
    }

    private void drawDayPullHint(Canvas canvas, int width, int height) {
        if (mDayOverpull == 0) return;
        float progress = Math.min(1f, Math.abs(mDayOverpull) / (DAY_SWITCH_PULL_DP * mDensity));
        String text = getContext().getString(mDayOverpull > 0
                ? R.string.timeline_next_day : R.string.timeline_previous_day);
        mSmallTextPaint.setTypeface(Typeface.DEFAULT_BOLD);
        float tw = mSmallTextPaint.measureText(text);
        Paint.FontMetrics fm = mSmallTextPaint.getFontMetrics();
        float th = fm.descent - fm.ascent;
        float boxW = tw + th * 1.6f;
        float boxH = th * 1.8f;
        float cx = mHoursWidth + (width - mHoursWidth) / 2f;
        float boxTop = mDayOverpull > 0
                ? height - boxH - 12 * mDensity
                : gridTop() + 12 * mDensity;
        int alpha = (int) (255 * progress);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(mHourLabelColor);
        mPaint.setAlpha((int) (alpha * 0.9f));
        mRectF.set(cx - boxW / 2f, boxTop, cx + boxW / 2f, boxTop + boxH);
        canvas.drawRoundRect(mRectF, boxH / 2f, boxH / 2f, mPaint);
        mPaint.setAlpha(255);
        mSmallTextPaint.setColor(mBgColor);
        mSmallTextPaint.setAlpha(alpha);
        canvas.drawText(text, cx - tw / 2f, boxTop + (boxH - th) / 2f - fm.ascent, mSmallTextPaint);
        mSmallTextPaint.setAlpha(255);
        mSmallTextPaint.setTypeface(Typeface.DEFAULT);
    }

    private Event findEventAt(float x, float y) {
        float dayW = dayWidth();
        if (y >= mHeaderHeight && y < gridTop() && x >= mHoursWidth) {
            // All-day strip
            int row = (int) ((y - mHeaderHeight) / mAllDayRowHeight);
            int day = (int) Math.floor(mDayPos + (x - mHoursWidth) / dayW);
            for (AllDayBar bar : mAllDayBars) {
                if (bar.row == row && day >= bar.startDay && day <= bar.endDay) {
                    return bar.event;
                }
            }
            return null;
        }
        if (x < mHoursWidth || y < gridTop()) return null;
        int day = (int) Math.floor(mDayPos + (x - mHoursWidth) / dayW);
        ArrayList<Segment> list = mSegmentsByDay.get(day);
        if (list == null) return null;
        float dayLeft = xForDay(day);
        for (Segment s : list) {
            float colW = dayW / s.columns;
            float left = dayLeft + s.column * colW;
            float right = left + colW;
            float top = yForMinute(s.startMinute);
            float bottom = Math.max(yForMinute(s.endMinute), top + 6 * mDensity);
            if (x >= left && x <= right && y >= top && y <= bottom) {
                return s.event;
            }
        }
        return null;
    }

    private class ScaleListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScaleBegin(ScaleGestureDetector d) {
            mScroller.forceFinished(true);
            mScaling = true;
            // Fingers side by side -> change how many days fit; above each other -> hour height
            mScaleHorizontal = Math.abs(d.getCurrentSpanX()) > Math.abs(d.getCurrentSpanY());
            float minSpan = 40 * mDensity;
            mScaleStartSpan = Math.max(minSpan,
                    mScaleHorizontal ? Math.abs(d.getCurrentSpanX()) : Math.abs(d.getCurrentSpanY()));
            mScaleStartVisibleDays = mVisibleDays;
            mScaleStartHourHeight = mHourHeight;
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector d) {
            float minSpan = 40 * mDensity;
            if (mScaleHorizontal) {
                float span = Math.max(minSpan, Math.abs(d.getCurrentSpanX()));
                float focusX = Math.max(mHoursWidth, d.getFocusX());
                double focusDay = mDayPos + (focusX - mHoursWidth) / dayWidth();
                mVisibleDays = clamp(mScaleStartVisibleDays * mScaleStartSpan / span,
                        MIN_VISIBLE_DAYS, MAX_VISIBLE_DAYS);
                mDayPos = focusDay - (focusX - mHoursWidth) / dayWidth();
                onHorizontalChanged();
            } else {
                float span = Math.max(minSpan, Math.abs(d.getCurrentSpanY()));
                float focusY = Math.max(gridTop(), d.getFocusY());
                float focusMinute = (focusY - gridTop() + mScrollY) / mHourHeight * 60f;
                mHourHeight = clamp(mScaleStartHourHeight * span / mScaleStartSpan,
                        MIN_HOUR_HEIGHT_DP * mDensity, MAX_HOUR_HEIGHT_DP * mDensity);
                mScrollY = focusMinute / 60f * mHourHeight - (focusY - gridTop());
                clampScrollY();
            }
            invalidate();
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector d) {
            mScaling = false;
            mScrollAxis = AXIS_NONE;
            savePrefs();
        }
    }
}
