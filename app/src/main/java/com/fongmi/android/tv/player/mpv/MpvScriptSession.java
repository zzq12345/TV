package com.fongmi.android.tv.player.mpv;

import androidx.media3.mpvplayer.MpvPlayer;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.ResUtil;

import org.json.JSONException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Degraded: the NewTV2 mpv AAR has no script API at all
 * (setLogListener / setStartupScripts / loadScript / getScriptData /
 * getInputBindings / unloadScript / runScriptBinding are all absent),
 * so Lua startup scripts and script buttons cannot run on mpv in this
 * hybrid build. Upstream 5.9.8 replaced the polling runner with a
 * private MpvScriptClient (openScript/addScriptDataListener/
 * getScriptBindings), which the old AAR also lacks, so none of that
 * logic can be kept here. The public interface is kept so callers compile
 * unchanged: every enabled script reports ERROR, run() returns false
 * (the UI shows the mpv_script_unavailable toast) and bindings() is
 * empty. Script definitions themselves are still stored by
 * MpvScripts and would work again if a script-capable AAR returns.
 */
public final class MpvScriptSession {

    public enum State {
        RUNNING, DONE, ERROR, TIMEOUT, LOADING, LOADED
    }

    public record Status(State state, String error) {
    }

    private final Map<String, Status> statuses = new HashMap<>();

    MpvScriptSession(MpvPlayer player, List<MpvScripts.Item> items) {
        // Player intentionally unused: no script entry point exists on
        // the old AAR to attach to. Parameter kept for the caller.
        reload(items, true, null);
    }

    void release() {
        statuses.clear();
    }

    void reload(List<MpvScripts.Item> items, boolean reloadStartupScripts, String reloadButtonId) {
        statuses.clear();
        for (MpvScripts.Item item : items) {
            if (item.enabled) statuses.put(item.id, new Status(State.ERROR, ResUtil.getString(R.string.mpv_script_failed)));
        }
    }

    boolean run(MpvScripts.Item item) {
        return false;
    }

    Status status(String id) {
        return statuses.get(id);
    }

    List<String> bindings() throws JSONException {
        return List.of();
    }
}
