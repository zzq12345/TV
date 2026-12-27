package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.EpgData;
import com.fongmi.android.tv.databinding.AdapterEpgDataBinding;
import com.fongmi.android.tv.utils.EpgLayout;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

public abstract class BaseEpgDataAdapter extends RecyclerView.Adapter<BaseEpgDataAdapter.ViewHolder> {

    private final Consumer<EpgData> onClick;
    private List<EpgData> items = Collections.emptyList();
    private LocalDate today;
    private long catchupStart;
    private EpgData selected;
    private RecyclerView recyclerView;
    private int generation;

    protected BaseEpgDataAdapter(Consumer<EpgData> onClick) {
        this.onClick = onClick;
    }

    public void setEpg(Epg epg, LocalDate today, long catchupStart, @Nullable EpgData selected) {
        int gen = ++generation;
        // EPG lands asynchronously seconds after a zap/import,
        // possibly while this list is mid-layout/scroll (guide
        // open): dispatching DiffUtil updates then throws
        // "Cannot call this method while RecyclerView is
        // computing a layout". Defer the whole update; a newer
        // setEpg/clear supersedes the deferred one by generation.
        if (recyclerView != null && recyclerView.isComputingLayout()) {
            postWhenIdle(gen, () -> applyEpg(epg, today, catchupStart, selected));
            return;
        }
        applyEpg(epg, today, catchupStart, selected);
    }

    private void applyEpg(Epg epg, LocalDate today, long catchupStart, @Nullable EpgData selected) {
        // Copy: epg.getList() is the producer's live list, and
        // the loader may keep mutating/sorting it after handing
        // it over, which corrupts the adapter's item count
        // ("Inconsistency detected"). Drop null rows as well:
        // a single null programme NPE'd the selection loop.
        List<EpgData> next = new ArrayList<>();
        if (epg != null) for (EpgData item : epg.getList()) if (item != null) next.add(item);
        DiffUtil.DiffResult diff = calculateDiff(next, today, catchupStart, selected);
        this.items = next;
        this.today = today;
        this.catchupStart = catchupStart;
        this.selected = selected;
        for (EpgData item : items) item.setSelected(selected);
        diff.dispatchUpdatesTo(this);
    }

    private DiffUtil.DiffResult calculateDiff(List<EpgData> next, LocalDate today, long catchupStart, @Nullable EpgData selected) {
        List<EpgData> previous = items;
        boolean dateChanged = today == null ? this.today != null : !today.equals(this.today);
        long previousStart = this.catchupStart;
        EpgData previousSelection = this.selected;
        return DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return previous.size();
            }

            @Override
            public int getNewListSize() {
                return next.size();
            }

            @Override
            public boolean areItemsTheSame(int oldPosition, int newPosition) {
                return previous.get(oldPosition).equals(next.get(newPosition));
            }

            @Override
            public boolean areContentsTheSame(int oldPosition, int newPosition) {
                EpgData oldItem = previous.get(oldPosition);
                EpgData newItem = next.get(newPosition);
                boolean sameSelection = oldItem.equals(previousSelection) == newItem.equals(selected);
                boolean sameRangeLabel = oldItem.isOutsideCatchupRange(previousStart) == newItem.isOutsideCatchupRange(catchupStart);
                return !dateChanged && sameSelection && sameRangeLabel && oldItem.getStart().equals(newItem.getStart()) && oldItem.getEnd().equals(newItem.getEnd());
            }
        }, false);
    }

    public void clear() {
        int gen = ++generation;
        if (recyclerView != null && recyclerView.isComputingLayout()) {
            postWhenIdle(gen, this::clearNow);
            return;
        }
        clearNow();
    }

    private void postWhenIdle(int gen, Runnable action) {
        RecyclerView view = recyclerView;
        if (view == null) return;
        view.post(() -> {
            if (gen != generation) return;
            if (view.isComputingLayout()) postWhenIdle(gen, action);
            else action.run();
        });
    }

    private void clearNow() {
        int size = items.size();
        items = Collections.emptyList();
        selected = null;
        if (size > 0) notifyItemRangeRemoved(0, size);
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView recyclerView) {
        this.recyclerView = recyclerView;
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        if (this.recyclerView == recyclerView) this.recyclerView = null;
    }

    public void setSelected(@Nullable EpgData selected) {
        EpgData previous = this.selected;
        this.selected = selected;
        for (int i = 0; i < items.size(); i++) {
            EpgData item = items.get(i);
            boolean shouldSelect = item.equals(selected);
            item.setSelected(shouldSelect);
            if (item.equals(previous) != shouldSelect) notifyItemChanged(i, Boolean.TRUE);
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ViewHolder holder = new ViewHolder(AdapterEpgDataBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
        holder.itemView.setOnClickListener(view -> onClick(holder.getBindingAdapterPosition()));
        return holder;
    }

    private void onClick(int position) {
        if (position < 0 || position >= items.size()) return;
        EpgData item = items.get(position);
        item.setSelected(selected);
        if (!item.isFuture()) onClick.accept(item);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        EpgData item = items.get(position);
        holder.binding.time.setText(EpgLayout.getTime(holder.itemView.getContext(), item, today));
        holder.binding.title.setText(item.getTitle());
        holder.binding.catchupRange.setVisibility(item.isOutsideCatchupRange(catchupStart) ? View.VISIBLE : View.GONE);
        holder.itemView.setSelected(item.equals(selected));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position, @NonNull List<Object> payloads) {
        if (position < 0 || position >= items.size()) return;
        if (!payloads.isEmpty() && payloads.stream().allMatch(Boolean.TRUE::equals)) holder.itemView.setSelected(items.get(position).equals(selected));
        else onBindViewHolder(holder, position);
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {

        final AdapterEpgDataBinding binding;

        ViewHolder(@NonNull AdapterEpgDataBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
