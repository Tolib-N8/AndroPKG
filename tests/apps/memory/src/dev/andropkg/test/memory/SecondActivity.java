package dev.andropkg.test.memory;

import android.app.Activity;
import android.app.ActivityManager;
import android.os.Bundle;
import android.widget.TextView;
import java.util.List;

/** Over the first one: the task has two, and the last time ends with all its activities. */
public class SecondActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Second");
        setContentView(t);
        App.say("second called by " + (getCallingActivity() == null ? null : getCallingActivity().getShortClassName())
                + " of " + getCallingPackage());
        if (getIntent().hasExtra("end")) t.postDelayed(this::end, 500);
    }

    private void end() {
        List<ActivityManager.AppTask> tasks = getSystemService(ActivityManager.class).getAppTasks();
        App.say("app tasks " + tasks.size());
        ActivityManager.RecentTaskInfo info = tasks.get(0).getTaskInfo();
        App.say("app task: " + info.numActivities + " activities, base " + info.baseActivity.getShortClassName()
                + ", top " + info.topActivity.getShortClassName() + ", intent " + info.baseIntent.getAction()
                + ", id is mine " + (info.taskId == getTaskId()) + ", running " + info.isRunning);
        if (App.wasHidden) tasks.get(0).finishAndRemoveTask();
        else finishAffinity();  // as an app's "Exit" does
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        App.say("second destroyed");
    }
}
