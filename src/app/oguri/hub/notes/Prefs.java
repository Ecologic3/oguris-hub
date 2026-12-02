package app.oguri.hub.notes;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * Notes module storage, one SharedPreferences file like every other
 * module: the sign-in (server, username, the short-lived access
 * token and the refresh cookie from sign-in), the last synced memo
 * stream per state as the offline cache, and the queue of changes
 * made while the server was unreachable. Nothing here leaves the
 * phone except the API calls themselves.
 */
public class Prefs {

    public static final String DEFAULT_SERVER = "https://mnemosyne:5230";

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getSharedPreferences("notes", Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------- sign-in

    public String getServer() {
        String server = sp.getString("server", DEFAULT_SERVER);
        // Since 1.17.6 the Memos front forces HTTPS (the dashboard
        // pattern); a server stored by an older build still says
        // http, so swap the scheme on read. saveSession stores
        // getServer(), which makes the swap permanent on next save.
        if (server.startsWith("http://")) {
            server = "https://" + server.substring("http://".length());
        }
        return server;
    }

    public String getUsername() {
        return sp.getString("username", "");
    }

    public String getAccessToken() {
        return sp.getString("access_token", "");
    }

    public long getAccessExpireMillis() {
        return sp.getLong("access_expire", 0);
    }

    public String getRefreshCookie() {
        return sp.getString("refresh_cookie", "");
    }

    public boolean hasSession() {
        return getAccessToken().length() > 0 || getRefreshCookie().length() > 0;
    }

    public void saveSession(String server, String username, String accessToken,
                            long expireMillis, String refreshCookie) {
        SharedPreferences.Editor e = sp.edit();
        e.putString("server", server);
        e.putString("username", username);
        if (accessToken != null) {
            e.putString("access_token", accessToken);
        }
        if (expireMillis > 0) {
            e.putLong("access_expire", expireMillis);
        }
        if (refreshCookie != null && refreshCookie.length() > 0) {
            e.putString("refresh_cookie", refreshCookie);
        }
        e.apply();
    }

    public void saveTokens(String accessToken, long expireMillis, String refreshCookie) {
        saveSession(getServer(), getUsername(), accessToken, expireMillis, refreshCookie);
    }

    public void clearSession() {
        sp.edit().remove("access_token").remove("access_expire")
                .remove("refresh_cookie").apply();
    }

    // ---------------------------------------------------------- stream cache

    private String cacheKey(String state) {
        return "ARCHIVED".equals(state) ? "cache_archived" : "cache_normal";
    }

    public List<Memo> getCache(String state) {
        try {
            return Memo.listFromJsonArray(new JSONArray(sp.getString(cacheKey(state), "[]")));
        } catch (Exception e) {
            return Memo.listFromJsonArray(null);
        }
    }

    public void saveCache(String state, List<Memo> memos) {
        sp.edit().putString(cacheKey(state), Memo.listToJsonArray(memos).toString()).apply();
    }

    /** Finds one memo by name across both state caches, or null. */
    public Memo findMemo(String name) {
        for (String state : new String[]{"NORMAL", "ARCHIVED"}) {
            for (Memo m : getCache(state)) {
                if (m.name.equals(name)) {
                    return m;
                }
            }
        }
        return null;
    }

    /** Inserts or replaces a memo in the cache of its own state. */
    public void upsertMemo(Memo memo) {
        List<Memo> list = getCache(memo.state);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).name.equals(memo.name)) {
                list.set(i, memo);
                saveCache(memo.state, list);
                return;
            }
        }
        list.add(0, memo);
        saveCache(memo.state, list);
    }

    public void removeMemo(String name) {
        for (String state : new String[]{"NORMAL", "ARCHIVED"}) {
            List<Memo> list = getCache(state);
            boolean changed = false;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).name.equals(name)) {
                    list.remove(i);
                    changed = true;
                }
            }
            if (changed) {
                saveCache(state, list);
            }
        }
    }

    /** Renames a cached memo (a queued create landing) in place. */
    public void renameMemo(String oldName, String newName) {
        for (String state : new String[]{"NORMAL", "ARCHIVED"}) {
            List<Memo> list = getCache(state);
            boolean changed = false;
            for (Memo m : list) {
                if (m.name.equals(oldName)) {
                    m.name = newName;
                    changed = true;
                }
            }
            if (changed) {
                saveCache(state, list);
            }
        }
    }

    // ---------------------------------------------------------- pending queue
    //
    // Ops are JSON objects, flushed in order:
    //   {"op":"create","local":"local-<id>","content":...,"visibility":...}
    //   {"op":"update","name":...,"content":...,"pinned":bool,"state":...}
    //   {"op":"delete","name":...}
    //   {"op":"attach","memo":<name or local name>,"file":<path>,
    //    "filename":...,"type":...}

    //
    // 1.19.2: every read-modify-write of the queue holds QUEUE_LOCK.
    // Sync used to flush from its own snapshot of the queue on a
    // background thread and write that snapshot back after each op,
    // so a memo saved during a sync (easily 12 s while mnemosyne is
    // unreachable) lost its queued create and stayed local forever.
    // Sync now takes one op at a time (peekPending) and removes only
    // that op from the queue as it stands (completeOp/completeCreate).
    public static final Object QUEUE_LOCK = new Object();

    public JSONArray getPending() {
        synchronized (QUEUE_LOCK) {
            try {
                return new JSONArray(sp.getString("pending", "[]"));
            } catch (Exception e) {
                return new JSONArray();
            }
        }
    }

    public void savePending(JSONArray ops) {
        synchronized (QUEUE_LOCK) {
            sp.edit().putString("pending", ops.toString()).apply();
        }
    }

    public void enqueue(JSONObject op) {
        synchronized (QUEUE_LOCK) {
            JSONArray ops = getPending();
            ops.put(op);
            savePending(ops);
        }
    }

    /**
     * A copy of the first queued op, or null when the queue is empty.
     * Null slots are dropped on the way.
     */
    public JSONObject peekPending() {
        synchronized (QUEUE_LOCK) {
            JSONArray ops = getPending();
            boolean dropped = false;
            while (ops.length() > 0 && ops.optJSONObject(0) == null) {
                ops.remove(0);
                dropped = true;
            }
            if (dropped) {
                savePending(ops);
            }
            if (ops.length() == 0) {
                return null;
            }
            try {
                return new JSONObject(ops.optJSONObject(0).toString());
            } catch (Exception e) {
                return null;
            }
        }
    }

    /**
     * Removes a sent op from the queue as it stands now. An op that
     * changed while it was in flight (an edit merged into a queued
     * update) no longer matches and stays queued, so the newer
     * content is sent on the next pass.
     */
    public void completeOp(JSONObject sent) {
        synchronized (QUEUE_LOCK) {
            JSONArray ops = getPending();
            String key = sent.toString();
            for (int i = 0; i < ops.length(); i++) {
                JSONObject op = ops.optJSONObject(i);
                if (op != null && key.equals(op.toString())) {
                    ops.remove(i);
                    savePending(ops);
                    return;
                }
            }
        }
    }

    /**
     * Removes a landed create and points every later op at the real
     * name. Any content edited in mid-flight is not lost: the editor
     * always queues an update for the same memo as well.
     */
    public void completeCreate(String local, String realName) {
        synchronized (QUEUE_LOCK) {
            JSONArray ops = getPending();
            JSONArray kept = new JSONArray();
            for (int i = 0; i < ops.length(); i++) {
                JSONObject op = ops.optJSONObject(i);
                if (op == null) {
                    continue;
                }
                if ("create".equals(op.optString("op"))
                        && local.equals(op.optString("local"))) {
                    continue;
                }
                try {
                    if (realName.length() > 0) {
                        if (local.equals(op.optString("name"))) {
                            op.put("name", realName);
                        }
                        if (local.equals(op.optString("memo"))) {
                            op.put("memo", realName);
                        }
                    }
                } catch (Exception ignored) {
                }
                kept.put(op);
            }
            savePending(kept);
        }
    }

    public boolean hasPendingFor(String name) {
        JSONArray ops = getPending();
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.optJSONObject(i);
            if (op == null) {
                continue;
            }
            if (name.equals(op.optString("name", ""))
                    || name.equals(op.optString("local", ""))
                    || name.equals(op.optString("memo", ""))) {
                return true;
            }
        }
        return false;
    }
}
