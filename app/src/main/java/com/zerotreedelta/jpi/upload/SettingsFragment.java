package com.zerotreedelta.jpi.upload;

import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.zerotreedelta.merge.flysto.FlyStoClient;
import com.zerotreedelta.merge.savvy.SavvyClient;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Three sections: JPI, Savvy (optional), FlySto (optional). Token entries are verified by loading the aircraft
 * list for the account. Network calls run on a background thread (blocking HttpURLConnection, no Volley).
 */
public class SettingsFragment extends PreferenceFragmentCompat {

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private AppSettings settings;

    private final ActivityResultLauncher<Uri> pickFolder =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), this::onFolderPicked);

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.settings_pref, rootKey);
        settings = new AppSettings(requireContext());

        EditTextPreference interval = findPreference(getString(R.string.pref_jpi_interval_key));
        interval.setSummaryProvider(p -> getString(R.string.summary_jpi_interval, String.valueOf(settings.recordIntervalSec())));
        interval.setOnBindEditTextListener(t -> t.setInputType(android.text.InputType.TYPE_CLASS_NUMBER));


        Preference savvyToken = findPreference(getString(R.string.pref_savvy_api_token_key));
        savvyToken.setOnPreferenceChangeListener((p, v) -> {
            loadSavvyAircraft(String.valueOf(v).trim(), true);
            return true;
        });
        Preference flystoToken = findPreference(getString(R.string.pref_flysto_token_key));
        flystoToken.setOnPreferenceChangeListener((p, v) -> {
            loadFlyStoAircraft(String.valueOf(v).trim(), true);
            return true;
        });

        Preference folder = findPreference(getString(R.string.pref_g5_folder_key));
        folder.setOnPreferenceClickListener(p -> {
            List<Uri> known = G5Card.known(requireContext());
            pickFolder.launch(known.isEmpty() ? null : known.get(0));
            return true;
        });
        Preference forget = findPreference(getString(R.string.pref_g5_forget_key));
        forget.setOnPreferenceClickListener(p -> {
            G5Card.forgetAll(requireContext());
            updateFolderSummary();
            toast("Forgot all cards - the next card inserted will ask for access");
            return true;
        });
        updateFolderSummary();

        if (settings.savvyToken() != null) loadSavvyAircraft(settings.savvyToken(), false);
        if (settings.flystoToken() != null) loadFlyStoAircraft(settings.flystoToken(), false);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    private void onFolderPicked(Uri uri) {
        if (uri == null) return;
        G5Card.remember(requireContext(), uri);
        updateFolderSummary();
        boolean ok = new G5Card(requireContext(), uri).available();
        toast(ok ? "G5 log found on the card" : "No DATA_LOG*.CSV found there yet - check the folder");
    }

    private void updateFolderSummary() {
        Preference folder = findPreference(getString(R.string.pref_g5_folder_key));
        List<Uri> known = G5Card.known(requireContext());
        folder.setSummary(known.isEmpty() ? getString(R.string.summary_g5_folder_none)
                : getResources().getQuantityString(R.plurals.summary_g5_folders, known.size(), known.size(), G5Card.describe(known.get(0))));
        findPreference(getString(R.string.pref_g5_forget_key)).setEnabled(!known.isEmpty());
    }

    private void loadSavvyAircraft(final String token, final boolean verify) {
        final ListPreference list = findPreference(getString(R.string.pref_savvy_aircraft_key));
        if (token.isEmpty()) return;
        io.execute(() -> {
            try {
                final List<SavvyClient.Aircraft> aircraft = new SavvyClient(token).aircraft();
                final String[] names = new String[aircraft.size()], ids = new String[aircraft.size()];
                for (int i = 0; i < aircraft.size(); i++) {
                    names[i] = aircraft.get(i).registration;
                    ids[i] = aircraft.get(i).id;
                }
                main.post(() -> {
                    if (!isAdded()) return;
                    list.setEntries(names);
                    list.setEntryValues(ids);
                    if (ids.length == 1 && list.getValue() == null) list.setValue(ids[0]);
                    refreshSummary(list);
                    if (verify) toast(ids.length == 0 ? "Savvy token OK, but no aircraft on the account" : "Savvy token verified");
                });
            } catch (Exception e) {
                if (verify) main.post(() -> toast("Unable to verify Savvy token: " + e.getMessage()));
            }
        });
    }

    private void loadFlyStoAircraft(final String token, final boolean verify) {
        final ListPreference list = findPreference(getString(R.string.pref_flysto_aircraft_key));
        if (token.isEmpty()) return;
        io.execute(() -> {
            try {
                final List<FlyStoClient.Aircraft> aircraft = new FlyStoClient(token).aircraft();
                final String[] names = new String[aircraft.size()], tails = new String[aircraft.size()];
                for (int i = 0; i < aircraft.size(); i++) {
                    names[i] = aircraft.get(i).toString();
                    tails[i] = aircraft.get(i).tailNumber;
                }
                main.post(() -> {
                    if (!isAdded()) return;
                    list.setEntries(names);
                    list.setEntryValues(tails);
                    if (tails.length == 1 && list.getValue() == null) list.setValue(tails[0]);
                    refreshSummary(list);
                    if (verify) toast(tails.length == 0 ? "FlySto token OK, no aircraft yet (the first upload creates it)" : "FlySto token verified");
                });
            } catch (Exception e) {
                if (verify) main.post(() -> toast("Unable to verify FlySto token: " + e.getMessage()));
            }
        });
    }

    /**
     * The entries arrive after the screen is drawn, and setEntries() doesn't redraw: the summary would keep
     * saying "Not set" (and re-picking the saved aircraft doesn't redraw either, since the value is unchanged).
     */
    private static void refreshSummary(ListPreference list) {
        list.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
    }

    private void toast(String msg) {
        if (getContext() != null) Toast.makeText(getContext(), msg, Toast.LENGTH_LONG).show();
    }
}
