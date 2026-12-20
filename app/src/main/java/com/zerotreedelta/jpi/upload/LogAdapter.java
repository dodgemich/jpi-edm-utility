package com.zerotreedelta.jpi.upload;

import android.view.LayoutInflater;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

/** Status lines; the log only grows (or its last line grows), so updates are inserts plus a last-line refresh. */
final class LogAdapter extends RecyclerView.Adapter<LogAdapter.Holder> {

    static final class Holder extends RecyclerView.ViewHolder {
        final TextView text;

        Holder(TextView v) {
            super(v);
            text = v;
        }
    }

    private List<String> lines = new ArrayList<>();

    /** @return true if lines were added (caller may want to scroll to the bottom) */
    boolean submit(List<String> next) {
        List<String> prev = lines;
        lines = next;
        boolean grownFromPrev = next.size() >= prev.size() && (prev.isEmpty()
                || (next.size() > prev.size() - 1 && next.get(0).equals(prev.get(0))));
        if (!grownFromPrev || prev.size() >= 2000) {
            notifyDataSetChanged();
            return true;
        }
        if (!prev.isEmpty()) notifyItemChanged(prev.size() - 1);
        if (next.size() > prev.size()) notifyItemRangeInserted(prev.size(), next.size() - prev.size());
        return true;
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder((TextView) LayoutInflater.from(parent.getContext()).inflate(R.layout.log_line, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        h.text.setText(lines.get(position));
    }

    @Override
    public int getItemCount() { return lines.size(); }
}
