/*
 * Etar Extended: screen that hosts the Timeline view (opened from the side menu).
 */
package com.android.calendar;

import static android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY;
import static android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME;
import static android.provider.CalendarContract.EXTRA_EVENT_END_TIME;

import android.content.ContentUris;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract;
import android.text.format.DateUtils;
import android.view.Menu;
import android.view.MenuItem;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.appcompat.app.AppCompatActivity;

import com.android.calendar.event.EditEventActivity;
import com.android.calendar.theme.DynamicThemeKt;

import ws.xsoh.etar.R;
import ws.xsoh.etar.databinding.SimpleFrameLayoutMaterialBinding;

public class TimelineActivity extends AppCompatActivity implements TimelineView.Listener {

    private static final int MENU_TODAY = 1;

    private EventLoader mEventLoader;
    private TimelineView mTimelineView;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    // Reload shortly after the calendar data changes (e.g. sync, or an event added elsewhere)
    private final Runnable mReloadRunnable = new Runnable() {
        @Override
        public void run() {
            if (mTimelineView != null) {
                mTimelineView.reload(true);
            }
        }
    };

    private final ContentObserver mObserver = new ContentObserver(mHandler) {
        @Override
        public boolean deliverSelfNotifications() {
            return true;
        }

        @Override
        public void onChange(boolean selfChange) {
            mHandler.removeCallbacks(mReloadRunnable);
            mHandler.postDelayed(mReloadRunnable, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicThemeKt.applyTheme(this);
        super.onCreate(savedInstanceState);

        SimpleFrameLayoutMaterialBinding binding =
                SimpleFrameLayoutMaterialBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        setSupportActionBar(binding.include.toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        setTitle(R.string.timeline_view);

        mEventLoader = new EventLoader(this);
        mTimelineView = new TimelineView(this, mEventLoader);
        mTimelineView.setListener(this);
        binding.bodyFrame.addView(mTimelineView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    @Override
    protected void onResume() {
        super.onResume();
        mEventLoader.startBackgroundThread();
        getContentResolver().registerContentObserver(CalendarContract.Events.CONTENT_URI,
                true, mObserver);
        mTimelineView.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mTimelineView.onPause();
        getContentResolver().unregisterContentObserver(mObserver);
        mHandler.removeCallbacks(mReloadRunnable);
        mEventLoader.stopBackgroundThread();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        MenuItem today = menu.add(Menu.NONE, MENU_TODAY, Menu.NONE, R.string.goto_today);
        today.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == MENU_TODAY) {
            mTimelineView.goToToday();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    // ---- TimelineView.Listener ----

    @Override
    public void onCenterDayChanged(long centerDayMillis) {
        setTitle(DateUtils.formatDateTime(this, centerDayMillis,
                DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_NO_MONTH_DAY
                        | DateUtils.FORMAT_SHOW_YEAR));
    }

    @Override
    public void onEventClicked(Event event) {
        Uri uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id);
        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
        intent.setClass(this, EventInfoActivity.class);
        intent.putExtra(EXTRA_EVENT_BEGIN_TIME, event.startMillis);
        intent.putExtra(EXTRA_EVENT_END_TIME, event.endMillis);
        intent.putExtra(EXTRA_EVENT_ALL_DAY, event.allDay);
        startActivity(intent);
    }

    @Override
    public void onEmptySlotLongPressed(long startMillis) {
        Intent intent = new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI);
        intent.setClass(this, EditEventActivity.class);
        intent.putExtra(EXTRA_EVENT_BEGIN_TIME, startMillis);
        intent.putExtra(EXTRA_EVENT_END_TIME, startMillis + DateUtils.HOUR_IN_MILLIS);
        startActivity(intent);
    }
}
