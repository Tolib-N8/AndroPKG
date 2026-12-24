package dev.andropkg.test.print;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Started through an IntentSender, for a result. */
public class AnswerActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_OK, new Intent().putExtra("answer", "yes"));
        finish();
    }
}
