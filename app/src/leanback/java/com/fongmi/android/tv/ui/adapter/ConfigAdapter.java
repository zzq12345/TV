package com.fongmi.android.tv.ui.adapter;

import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.databinding.AdapterConfigBinding;

import java.util.List;

public class ConfigAdapter extends RecyclerView.Adapter<ConfigAdapter.ViewHolder> {

    private final OnClickListener listener;
    private List<Config> mItems;
    private RecyclerView recycler;
    private boolean readOnly;

    public ConfigAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public interface OnClickListener {

        void onTextClick(Config item);

        void onDeleteClick(Config item);
    }

    public ConfigAdapter readOnly(boolean readOnly) {
        this.readOnly = readOnly;
        return this;
    }

    public ConfigAdapter addAll(int type) {
        mItems = Config.getAll(type);
        if (!readOnly) mItems.remove(getCurrentConfig(type));
        return this;
    }

    private Config getCurrentConfig(int type) {
        return switch (type) {
            case 0 -> VodConfig.get().getConfig();
            case 1 -> LiveConfig.get().getConfig();
            case 2 -> WallConfig.get().getConfig();
            default -> null;
        };
    }

    public int remove(Config item) {
        int position = mItems.indexOf(item);
        if (position == -1) return -1;
        item.delete();
        mItems.remove(position);
        notifyItemRemoved(position);
        // Deleting must not leave focus parked on the next row's delete icon.
        if (getItemCount() > 0 && recycler != null) {
            int target = Math.min(position, getItemCount() - 1);
            recycler.post(() -> focusText(target, 3));
        }
        return getItemCount();
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterConfigBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onAttachedToRecyclerView(recyclerView);
        recycler = recyclerView;
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onDetachedFromRecyclerView(recyclerView);
        if (recycler == recyclerView) recycler = null;
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Config item = mItems.get(position);
        holder.binding.text.setText(item.getDesc());
        holder.binding.text.setOnClickListener(v -> listener.onTextClick(item));
        holder.binding.text.setOnKeyListener((v, keyCode, event) -> onKey(holder, false, keyCode, event));
        holder.binding.delete.setVisibility(readOnly ? View.GONE : View.VISIBLE);
        holder.binding.delete.setOnClickListener(v -> listener.onDeleteClick(item));
        holder.binding.delete.setOnKeyListener((v, keyCode, event) -> onKey(holder, true, keyCode, event));
    }

    /**
     * Vertical keys always land on a title row: holding/repeating Up or Down must
     * never travel down the delete-icon column and stop there. The delete icon is
     * only reached with Right from its title, and Left returns to the title.
     */
    private boolean onKey(ViewHolder holder, boolean delete, int keyCode, KeyEvent event) {
        boolean vertical = keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
        boolean horizontal = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
        if (!vertical && !horizontal) return false;
        if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
        if (horizontal) {
            if (!delete && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && holder.binding.delete.getVisibility() == View.VISIBLE) {
                holder.binding.delete.requestFocus();
            } else if (delete && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                holder.binding.text.requestFocus();
            }
            return true;
        }
        int position = holder.getBindingAdapterPosition();
        if (position == RecyclerView.NO_POSITION) return true;
        int target = position + (keyCode == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
        if (target < 0 || target >= getItemCount()) {
            // At either end, step off the delete icon back onto its title row.
            if (delete) holder.binding.text.requestFocus();
            return true;
        }
        focusText(target, 3);
        return true;
    }

    private void focusText(int position, int attempts) {
        if (recycler == null || position < 0 || position >= getItemCount()) return;
        RecyclerView.ViewHolder holder = recycler.findViewHolderForAdapterPosition(position);
        if (holder instanceof ViewHolder) {
            ((ViewHolder) holder).binding.text.requestFocus();
        } else if (attempts > 0) {
            recycler.scrollToPosition(position);
            recycler.post(() -> focusText(position, attempts - 1));
        }
    }

    public class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterConfigBinding binding;

        public ViewHolder(@NonNull AdapterConfigBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
