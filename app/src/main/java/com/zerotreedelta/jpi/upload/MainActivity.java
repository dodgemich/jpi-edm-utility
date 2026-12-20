package com.zerotreedelta.jpi.upload;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

/** Home: status log plus START/STOP/RESUME and SKIP. The work itself lives in {@link DownloadViewModel}. */
public class MainActivity extends AppCompatActivity {

    private DownloadViewModel vm;
    /** Plain folder picker (no removable card detected yet). */
    private final ActivityResultLauncher<Uri> pickFolder =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> vm.folderPicked(uri));
    /** Picker opened on the inserted card itself (StorageVolume.createOpenDocumentTreeIntent). */
    private final ActivityResultLauncher<Intent> pickOnVolume =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r ->
                    vm.folderPicked(r.getResultCode() == RESULT_OK && r.getData() != null ? r.getData().getData() : null));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        Insets.padForSystemBars(findViewById(R.id.root));
        setSupportActionBar(findViewById(R.id.toolbar));

        vm = new ViewModelProvider(this).get(DownloadViewModel.class);

        RecyclerView list = findViewById(R.id.log);
        // lines fill from the top; once they reach the bottom the list follows the newest line
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setItemAnimator(null);
        LogAdapter adapter = new LogAdapter();
        list.setAdapter(adapter);
        vm.lines().observe(this, lines -> {
            // follow the tail unless the user scrolled up to read
            boolean atBottom = !list.canScrollVertically(1);
            adapter.submit(lines);
            if (atBottom && adapter.getItemCount() > 0) list.scrollToPosition(adapter.getItemCount() - 1);
        });

        Button main = findViewById(R.id.main_button);
        Button skip = findViewById(R.id.skip_button);
        TextView stage = findViewById(R.id.stage);
        main.setOnClickListener(v -> vm.mainButton());
        skip.setOnClickListener(v -> vm.skip());
        vm.stage().observe(this, s -> {
            stage.setText(s.label);
            main.setText(s == DownloadViewModel.Stage.WAIT_SD ? R.string.button_resume
                    : s.busy() ? R.string.button_stop : R.string.button_start);
            skip.setVisibility(s == DownloadViewModel.Stage.SAVVY || s == DownloadViewModel.Stage.WAIT_SD ? View.VISIBLE : View.GONE);
            // keep the screen on while something is running
            if (s.busy()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
        vm.cardPick().observe(this, pick -> {
            if (pick == null) return;
            vm.cardPickHandled();
            if (pick.volume != null) pickOnVolume.launch(pick.volume.createOpenDocumentTreeIntent());
            else pickFolder.launch(null);
        });
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.settings_menu, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.action_settings) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
