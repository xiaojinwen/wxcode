package xiaojw.hook;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import de.robv.android.xposed.XposedBridge;

/**
 * 远端版本配置更新检测器。
 *
 * <p>职责：
 * <ul>
 *   <li>从 wxcode-hook-config 仓库拉取完整配置（直连失败时自动切换 GitHub 加速代理，
 *       代理清单来自 https://github.akams.cn/ 页面内列出的节点）；</li>
 *   <li>与当前生效配置做结构化对比，算出「新增版本 / 变更字段 / 远端已移除」；</li>
 *   <li>只在远端内容发生变化时提醒一次（用内容摘要去重），有新版本才会再次提醒；</li>
 *   <li>把拉取结果暂存到 SharedPreferences，供配置页展示，用户确认后再落盘。</li>
 * </ul>
 */
public final class ConfigUpdater {

    private static final String TAG = "xiaojw-wxcode";

    /** 远端完整配置地址（用户指定的官方链接）。 */
    public static final String REMOTE_CONFIG_URL =
            "https://raw.githubusercontent.com/xiaojinwen/wxcode-hook-config/refs/heads/master/config/all_configs_domestic.json";

    /** 配置仓库主页（页面上的「前往仓库」按钮使用）。 */
    public static final String CONFIG_HOME_URL = "https://github.com/xiaojinwen/wxcode-hook-config";

    /** 代理清单来源页，方便后续增删节点时回溯。 */
    public static final String PROXY_SOURCE_URL = "https://github.akams.cn/";

    /**
     * 内置 GitHub 加速代理前缀（均取自 github.akams.cn 的节点列表，并实测可拉取 raw 文件）。
     * 使用方式：{proxy} + "/" + 完整远端 URL。
     */
    public static final String[] PROXY_PREFIXES = {
            "https://ghproxy.net",
            "https://gh-proxy.com",
            "https://gh.chjina.com",
            "https://gh.idayer.com",
            "https://ghp.keleyaa.com",
            "https://gh.noki.icu",
            "https://g.blfrp.cn",
            "https://gh.sixyin.com",
            "https://github.ednovas.xyz",
            "https://git.669966.xyz",
            "https://proxy.yaoyaoling.net",
            "https://ghproxy.monkeyray.net"
    };

    // ========== SharedPreferences 键名 ==========

    /** 最近一次成功拉取所用通道（直连或代理域名），下次优先复用。 */
    private static final String KEY_LAST_CHANNEL = "update_last_channel";
    /** 用户自定义代理前缀（留空表示只用内置节点）。 */
    private static final String KEY_CUSTOM_PROXY = "update_custom_proxy";
    /** 已暂存但尚未应用的远端配置原文。 */
    private static final String KEY_PENDING_JSON = "update_pending_json";
    /** 暂存配置的摘要。 */
    private static final String KEY_PENDING_DIGEST = "update_pending_digest";
    /** 暂存时间。 */
    private static final String KEY_PENDING_AT = "update_pending_at";
    /** 暂存时使用的通道。 */
    private static final String KEY_PENDING_CHANNEL = "update_pending_channel";
    /** 最近一次拉取失败原因。 */
    private static final String KEY_PENDING_ERROR = "update_pending_error";
    /** 已提醒过的内容摘要——保证同一份内容只提醒一次。 */
    private static final String KEY_NOTIFIED_DIGEST = "update_notified_digest";
    /** 已主动弹过网页确认框的内容摘要——同一份内容只主动弹一次。 */
    private static final String KEY_PROMPTED_DIGEST = "update_prompted_digest";
    /** 自动检测开关。 */
    private static final String KEY_AUTO_ENABLED = "update_auto_enabled";
    /** 自动检测间隔（小时）。 */
    private static final String KEY_AUTO_INTERVAL = "update_auto_interval_hours";
    /** 最近一次「尝试」检测的时间（成功失败都记），用于自动检测节流。 */
    private static final String KEY_LAST_CHECK_MS = "update_last_check_ms";
    /** 本次微信启动时实际生效的配置摘要——用于识别「改完配置后是否已重启」。 */
    private static final String KEY_ACTIVE_DIGEST = "update_active_config_digest";
    /** 本次微信启动时记录生效配置的时间。 */
    private static final String KEY_ACTIVE_AT = "update_active_config_at";

    private static final int NOTIFICATION_ID = 0x7702;
    private static final String CHANNEL_ID = "wxcode_config_update";
    private static final String CHANNEL_NAME = "配置更新提醒";

    /** 单个通道的连接/读取超时上限。 */
    private static final int ATTEMPT_TIMEOUT_MS = 6000;

    private ConfigUpdater() {
    }

    // ==================== 公共 API ====================

    /**
     * 拉取远端配置并与本地对比。
     *
     * @param ctx         上下文（微信 Application）
     * @param currentJson 当前生效配置
     * @param manual      是否为用户在配置页手动触发。
     *                    自动检测(manual=false)发现更新才弹系统通知，且同一份内容只弹一次；
     *                    手动检测时用户就在页面上看结果，不弹通知也不消耗提醒额度，
     *                    这样下次启动的自动检测仍能正常提醒。
     * @return 结果 JSON，字段见 {@link #diff(JSONObject, JSONObject)} 及 success/digest/channel/checkedAt/notified/error
     */
    public static JSONObject check(Context ctx, String currentJson, boolean manual) {
        JSONObject result = new JSONObject();
        try {
            String body = fetchRemote(ctx);
            JSONObject remote = new JSONObject(body);
            JSONObject current = new JSONObject(currentJson == null || currentJson.isEmpty() ? "{}" : currentJson);
            String digest = digest(remote);
            JSONObject diff = diff(current, remote);
            String checkedAt = now();
            String channel = sp(ctx).getString(KEY_LAST_CHANNEL, "");

            SharedPreferences.Editor editor = sp(ctx).edit()
                    .putString(KEY_PENDING_JSON, body)
                    .putString(KEY_PENDING_DIGEST, digest)
                    .putString(KEY_PENDING_AT, checkedAt)
                    .putString(KEY_PENDING_CHANNEL, channel)
                    .remove(KEY_PENDING_ERROR);
            editor.apply();

            boolean hasUpdate = diff.optBoolean("hasUpdate", false);
            boolean notified = false;
            if (hasUpdate) {
                // 摘要相同说明这份内容已经提醒过（弹过通知或被忽略），不再重复打扰
                String notifiedDigest = sp(ctx).getString(KEY_NOTIFIED_DIGEST, "");
                if (!digest.equals(notifiedDigest)) {
                    if (!manual) {
                        notified = postNotification(ctx,
                                diff.optJSONArray("added") != null ? diff.optJSONArray("added").length() : 0,
                                diff.optJSONArray("updated") != null ? diff.optJSONArray("updated").length() : 0,
                                diff.optJSONArray("removed") != null ? diff.optJSONArray("removed").length() : 0);
                        sp(ctx).edit().putString(KEY_NOTIFIED_DIGEST, digest).apply();
                        XposedBridge.log(TAG + " 配置更新提醒" + (notified ? "已发送" : "发送失败(通知权限?)")
                                + " digest=" + shortDigest(digest));
                    } else {
                        // 手动检测：用户正在页面上看差异，不弹通知，也不消耗提醒额度，
                        // 这样下次启动的自动检测仍会正常提醒一次
                        XposedBridge.log(TAG + " 手动检测发现更新 digest=" + shortDigest(digest) + "（不弹通知）");
                    }
                }
            }

            String promptedDigest = sp(ctx).getString(KEY_PROMPTED_DIGEST, "");
            result.put("success", true);
            result.put("hasPending", true);
            result.put("hasUpdate", hasUpdate);
            result.put("needsPrompt", hasUpdate && !digest.equals(promptedDigest));
            result.put("digest", digest);
            result.put("checkedAt", checkedAt);
            result.put("channel", channel);
            result.put("remoteUrl", REMOTE_CONFIG_URL);
            result.put("notified", notified);
            copyDiffInto(diff, result);
            fillRestartState(ctx, currentJson, result);
        } catch (Throwable t) {
            String msg = describe(t);
            XposedBridge.log(TAG + " 配置更新检测失败: " + msg);
            try {
                sp(ctx).edit().putString(KEY_PENDING_ERROR, msg).apply();
                result.put("success", false);
                result.put("error", msg);
                result.put("hasPending", sp(ctx).contains(KEY_PENDING_JSON));
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                sp(ctx).edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply();
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    /**
     * 自动检测是否需要现在跑一次：开关打开，且距上次尝试已超过设定间隔。
     * 微信启动时调用，未到间隔就不打扰网络。
     */
    public static boolean shouldAutoCheckNow(Context ctx) {
        try {
            if (!isAutoCheckEnabled(ctx)) return false;
            long last = sp(ctx).getLong(KEY_LAST_CHECK_MS, 0L);
            if (last <= 0L) return true;
            return System.currentTimeMillis() - last >= autoCheckIntervalMs(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 只读地报告上次检测结果（不发网络请求），与当前配置重新比对，
     * 供配置页打开时展示。
     */
    public static JSONObject state(Context ctx, String currentJson) {
        JSONObject result = new JSONObject();
        try {
            SharedPreferences prefs = sp(ctx);
            String pending = prefs.getString(KEY_PENDING_JSON, null);
            result.put("success", true);
            result.put("autoEnabled", prefs.getBoolean(KEY_AUTO_ENABLED, true));
            result.put("intervalHours", prefs.getInt(KEY_AUTO_INTERVAL, 6));
            result.put("customProxy", prefs.getString(KEY_CUSTOM_PROXY, ""));
            result.put("proxies", new JSONArray(java.util.Arrays.asList(PROXY_PREFIXES)));
            result.put("remoteUrl", REMOTE_CONFIG_URL);
            result.put("proxySource", PROXY_SOURCE_URL);
            fillRestartState(ctx, currentJson, result);
            String error = prefs.getString(KEY_PENDING_ERROR, null);
            if (error != null && !error.isEmpty()) {
                result.put("error", error);
            }
            if (pending == null || pending.isEmpty()) {
                result.put("hasPending", false);
                result.put("hasUpdate", false);
                result.put("needsPrompt", false);
                return result;
            }
            JSONObject remote = new JSONObject(pending);
            JSONObject current = new JSONObject(currentJson == null || currentJson.isEmpty() ? "{}" : currentJson);
            JSONObject diff = diff(current, remote);
            String pendingDigest = prefs.getString(KEY_PENDING_DIGEST, digest(remote));
            result.put("hasPending", true);
            result.put("hasUpdate", diff.optBoolean("hasUpdate", false));
            result.put("needsPrompt", diff.optBoolean("hasUpdate", false)
                    && !pendingDigest.equals(prefs.getString(KEY_PROMPTED_DIGEST, "")));
            result.put("digest", pendingDigest);
            result.put("checkedAt", prefs.getString(KEY_PENDING_AT, ""));
            result.put("channel", prefs.getString(KEY_PENDING_CHANNEL, ""));
            copyDiffInto(diff, result);
        } catch (Throwable t) {
            try {
                result.put("success", false);
                result.put("error", describe(t));
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    /**
     * 记录本次微信启动时实际生效的配置摘要。启动加载完配置后调用，
     * 之后与该摘要不一致的当前配置即为「已修改但尚未重启生效」。
     */
    public static void markActive(Context ctx, String configJson) {
        try {
            if (configJson == null || configJson.isEmpty()) return;
            String d = digest(new JSONObject(configJson));
            sp(ctx).edit()
                    .putString(KEY_ACTIVE_DIGEST, d)
                    .putString(KEY_ACTIVE_AT, now())
                    .apply();
            XposedBridge.log(TAG + " 已记录本次启动生效配置 digest=" + shortDigest(d));
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 记录生效配置摘要失败: " + describe(t));
        }
    }

    /**
     * 计算「配置是否已修改但微信未重启」：
     * 当前配置摘要与本次启动时记录的生效摘要不一致即为需要重启。
     * 结果写入 restartRequired / activeConfigAt（以及可选的两个摘要）。
     */
    private static void fillRestartState(Context ctx, String currentJson, JSONObject result) throws Exception {
        SharedPreferences prefs = sp(ctx);
        String active = prefs.getString(KEY_ACTIVE_DIGEST, "");
        String current = "";
        try {
            if (currentJson != null && !currentJson.isEmpty()) {
                current = digest(new JSONObject(currentJson));
            }
        } catch (Throwable ignored) {
        }
        boolean known = !active.isEmpty();
        boolean changed = known && !current.isEmpty() && !active.equals(current);
        result.put("restartRequired", changed);
        if (known) {
            result.put("activeConfigAt", prefs.getString(KEY_ACTIVE_AT, ""));
            result.put("activeDigest", active);
            if (!current.isEmpty()) result.put("currentDigest", current);
        }
    }

    /**
     * 取出已暂存的远端配置原文（用于「立即更新」落盘）。没有暂存时返回 null。
     */
    public static String pendingConfig(Context ctx) {
        return sp(ctx).getString(KEY_PENDING_JSON, null);
    }

    /** 是否已有暂存配置可供应用。 */
    public static boolean hasPending(Context ctx) {
        String pending = pendingConfig(ctx);
        return pending != null && !pending.isEmpty();
    }

    /** 应用更新后调用：记录摘要，避免之后重复提醒同一份内容。 */
    public static void markApplied(Context ctx) {
        String digest = sp(ctx).getString(KEY_PENDING_DIGEST, "");
        if (!digest.isEmpty()) {
            sp(ctx).edit()
                    .putString(KEY_NOTIFIED_DIGEST, digest)
                    .putString(KEY_PROMPTED_DIGEST, digest)
                    .apply();
        }
    }

    /** 忽略本次提醒：把当前暂存内容记为「已提醒」「已弹窗」，不再通知/弹窗。 */
    public static void dismiss(Context ctx) {
        String digest = sp(ctx).getString(KEY_PENDING_DIGEST, "");
        if (!digest.isEmpty()) {
            sp(ctx).edit()
                    .putString(KEY_NOTIFIED_DIGEST, digest)
                    .putString(KEY_PROMPTED_DIGEST, digest)
                    .apply();
        }
    }

    /**
     * 标记某个远端内容摘要的网页确认框已经弹过，同一份内容不再主动弹窗。
     * digest 为空时使用最近一次暂存的摘要。
     */
    public static void markPrompted(Context ctx, String digest) {
        String d = (digest == null || digest.isEmpty())
                ? sp(ctx).getString(KEY_PENDING_DIGEST, "") : digest;
        if (d != null && !d.isEmpty()) {
            sp(ctx).edit().putString(KEY_PROMPTED_DIGEST, d).apply();
        }
    }

    public static boolean isAutoCheckEnabled(Context ctx) {
        return sp(ctx).getBoolean(KEY_AUTO_ENABLED, true);
    }

    /** 自动检测间隔毫秒，下限 1 小时。 */
    public static long autoCheckIntervalMs(Context ctx) {
        int hours = sp(ctx).getInt(KEY_AUTO_INTERVAL, 6);
        if (hours < 1) hours = 1;
        return hours * 3600L * 1000L;
    }

    /** 保存自动检测设置。auto/interval/proxy 传 null 表示不改。 */
    public static void saveSettings(Context ctx, Boolean auto, Integer intervalHours, String proxy) {
        SharedPreferences.Editor editor = sp(ctx).edit();
        if (auto != null) editor.putBoolean(KEY_AUTO_ENABLED, auto);
        if (intervalHours != null) editor.putInt(KEY_AUTO_INTERVAL, Math.max(1, Math.min(168, intervalHours)));
        if (proxy != null) editor.putString(KEY_CUSTOM_PROXY, proxy.trim());
        editor.apply();
    }

    // ==================== 网络拉取 ====================

    /**
     * 按「自定义代理 → 上次成功通道 → 直连 → 内置代理」的顺序拉取远端配置。
     *
     * <p>超时按通道数计算：每个通道最多 {@link #ATTEMPT_TIMEOUT_MS} 毫秒，
     * 总预算 = 通道数 × 单通道超时。自定义代理本身也是候选通道之一，
     * 因此配置了自定义代理时会自然多出对应的时间。
     */
    public static String fetchRemote(Context ctx) throws Exception {
        SharedPreferences prefs = sp(ctx);
        String custom = prefs.getString(KEY_CUSTOM_PROXY, "");
        String lastChannel = prefs.getString(KEY_LAST_CHANNEL, "");

        Set<String> candidates = new LinkedHashSet<>();
        if (custom != null && !custom.trim().isEmpty()) {
            candidates.add(normalizeProxy(custom.trim()));
        }
        if (lastChannel != null && !lastChannel.isEmpty() && !"direct".equals(lastChannel)) {
            candidates.add(lastChannel);
        }
        candidates.add("direct");
        for (String p : PROXY_PREFIXES) {
            candidates.add(p);
        }

        // 总超时 = 通道数 × 单通道超时（含自定义代理通道）
        long totalBudget = (long) candidates.size() * ATTEMPT_TIMEOUT_MS;
        long deadline = System.currentTimeMillis() + totalBudget;
        XposedBridge.log(TAG + " 远端配置拉取：通道数=" + candidates.size()
                + " 单通道超时=" + ATTEMPT_TIMEOUT_MS + "ms 总预算=" + totalBudget + "ms");
        List<String> errors = new ArrayList<>();
        int attempts = 0;
        int index = 0;
        for (String channel : candidates) {
            index++;
            long remaining = deadline - System.currentTimeMillis();
            if (remaining < 500) {
                errors.add("总超时");
                break;
            }
            // 每个通道独立分配单通道超时；预算按剩余通道数兜底
            long remainingChannels = candidates.size() - index + 1L;
            int timeout = (int) Math.min(ATTEMPT_TIMEOUT_MS, Math.min(remaining, remainingChannels * ATTEMPT_TIMEOUT_MS));
            String url = "direct".equals(channel) ? REMOTE_CONFIG_URL : channel + "/" + REMOTE_CONFIG_URL;
            try {
                String body = httpGet(url, timeout);
                if (!looksLikeConfig(body)) {
                    errors.add(nameOf(channel) + ":内容校验失败");
                    continue;
                }
                // 校验通过后再解析一次，确保是合法 JSON 对象
                JSONObject obj = new JSONObject(body);
                if (obj.length() == 0) {
                    errors.add(nameOf(channel) + ":空配置");
                    continue;
                }
                prefs.edit().putString(KEY_LAST_CHANNEL, channel).apply();
                XposedBridge.log(TAG + " 远端配置拉取成功 通道=" + nameOf(channel) + " 字节=" + body.length()
                        + " 尝试次数=" + (attempts + 1));
                return body;
            } catch (Throwable t) {
                errors.add(nameOf(channel) + ":" + t.getClass().getSimpleName());
                attempts++;
            }
        }
        throw new Exception("所有通道均不可用(" + (errors.isEmpty() ? "无可用节点" : join(errors, ", ")) + ")");
    }

    private static String httpGet(String url, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "wxcode-config-updater/" + ServerContext.PLUGIN_VERSION);
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Connection", "close");
            int code = conn.getResponseCode();
            if (code != 200 && code != 302 && code != 301) {
                throw new Exception("HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            StringBuilder sb = new StringBuilder(4096);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
                char[] buf = new char[2048];
                int n;
                while ((n = reader.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 2 * 1024 * 1024) break; // 防御：异常大响应
                }
            }
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 粗略校验响应确实是配置（HTML 错误页/空响应直接判失败）。 */
    private static boolean looksLikeConfig(String body) {
        if (body == null) return false;
        String t = body.trim();
        if (t.length() < 20 || !t.startsWith("{")) return false;
        return t.contains("\"common\"") || t.contains("\"j1\"");
    }

    // ==================== 差异比对 ====================

    /**
     * 比对远端配置与当前配置。
     *
     * <p>hasUpdate 只统计「新增版本」与「字段变更」。远端删掉的版本仅作提示：
     * 应用更新是把远端配置叠加到用户配置上，删掉的版本不会真的消失，
     * 若把移除也算作更新会导致「应用后仍提示有更新」的死循环。
     */
    public static JSONObject diff(JSONObject current, JSONObject remote) throws Exception {
        JSONArray added = new JSONArray();
        JSONArray updated = new JSONArray();
        JSONArray removed = new JSONArray();
        int unchanged = 0;

        JSONObject cur = current == null ? new JSONObject() : current;
        JSONObject rem = remote == null ? new JSONObject() : remote;

        for (String key : sortedKeys(rem)) {
            JSONObject remoteItem = rem.optJSONObject(key);
            if (remoteItem == null) continue;
            JSONObject curItem = cur.optJSONObject(key);
            if (curItem == null) {
                // 新增版本连同完整字段一起返回，页面才能展示「新增了什么配置」
                added.put(new JSONObject().put("version", key).put("fields", remoteItem));
                continue;
            }
            JSONArray changes = fieldChanges(curItem, remoteItem);
            if (changes.length() > 0) {
                updated.put(new JSONObject().put("version", key).put("changes", changes));
            } else {
                unchanged++;
            }
        }
        for (String key : sortedKeys(cur)) {
            if (cur.optJSONObject(key) == null) continue;
            if (!rem.has(key)) removed.put(key);
        }

        JSONObject result = new JSONObject();
        result.put("added", added);
        result.put("updated", updated);
        result.put("removed", removed);
        result.put("unchangedCount", unchanged);
        result.put("remoteCount", added.length() + updated.length() + unchanged);
        result.put("hasUpdate", added.length() > 0 || updated.length() > 0);
        return result;
    }

    /** 比较同一版本条目内各字段，返回 [{field, from, to}]。 */
    private static JSONArray fieldChanges(JSONObject from, JSONObject to) throws Exception {
        JSONArray changes = new JSONArray();
        Set<String> keys = new TreeSet<>();
        for (String k : sortedKeys(to)) keys.add(k);
        for (String k : sortedKeys(from)) keys.add(k);
        for (String field : keys) {
            String a = from.optString(field, "");
            String b = to.optString(field, "");
            if (!a.equals(b)) {
                JSONObject item = new JSONObject();
                item.put("field", field);
                item.put("from", a);
                item.put("to", b);
                changes.put(item);
            }
        }
        return changes;
    }

    private static List<String> sortedKeys(JSONObject obj) {
        List<String> keys = new ArrayList<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) keys.add(it.next());
        java.util.Collections.sort(keys);
        return keys;
    }

    private static void copyDiffInto(JSONObject diff, JSONObject target) throws Exception {
        target.put("added", diff.optJSONArray("added") != null ? diff.optJSONArray("added") : new JSONArray());
        target.put("updated", diff.optJSONArray("updated") != null ? diff.optJSONArray("updated") : new JSONArray());
        target.put("removed", diff.optJSONArray("removed") != null ? diff.optJSONArray("removed") : new JSONArray());
        target.put("unchangedCount", diff.optInt("unchangedCount", 0));
        target.put("remoteCount", diff.optInt("remoteCount", 0));
    }

    // ==================== 摘要 / 通知 ====================

    /** 内容摘要：对规范化（键排序）后的 JSON 做 SHA-256。 */
    public static String digest(JSONObject config) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] raw = md.digest(canonical(config).getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    /** 键按字典序递归输出，保证同一份配置得到同样的摘要。 */
    private static String canonical(JSONObject obj) throws Exception {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (String key : sortedKeys(obj)) {
            if (!first) sb.append(',');
            first = false;
            sb.append(JSONObject.quote(key)).append(':');
            Object value = obj.get(key);
            if (value instanceof JSONObject) {
                sb.append(canonical((JSONObject) value));
            } else if (value instanceof JSONArray) {
                sb.append(((JSONArray) value).toString());
            } else {
                sb.append(JSONObject.quote(String.valueOf(value)));
            }
        }
        return sb.append('}').toString();
    }

    /**
     * 发送一条测试通知，用于验证系统通知权限/渠道是否可用。
     * 使用与真实更新提醒相同的通知渠道和样式，但标题明确标注“测试”。
     */
    public static boolean postTestNotification(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            Notification.Builder builder = buildNotification(ctx, "wxcode 测试通知",
                    "如果你看到这条通知，说明配置更新提醒可以正常送达 · 点按打开配置页");
            if (builder == null) return false;
            nm.notify(NOTIFICATION_ID + 1, builder.build());
            XposedBridge.log(TAG + " 测试通知已发送");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 测试通知发送失败: " + t.getClass().getSimpleName() + " " + t.getMessage());
            return false;
        }
    }

    /**
     * 构建通知对象（含渠道创建、图标、点击跳转），真实提醒与测试通知共用。
     */
    private static Notification.Builder buildNotification(Context ctx, String title, String content) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return null;
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_DEFAULT);
                channel.setDescription("wxcode 版本配置有更新时提醒一次");
                nm.createNotificationChannel(channel);
                builder = new Notification.Builder(ctx, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(ctx);
            }
            builder.setSmallIcon(android.R.drawable.stat_notify_sync);
            builder.setContentTitle(title);
            builder.setContentText(content);
            builder.setAutoCancel(true);
            builder.setWhen(System.currentTimeMillis());
            builder.setShowWhen(true);

            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(configPageUrl()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pending = PendingIntent.getActivity(ctx, 0x7701, intent, flags);
            builder.setContentIntent(pending);
            return builder;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 构建通知失败: " + t.getClass().getSimpleName() + " " + t.getMessage());
            return null;
        }
    }

    /**
     * 发送系统通知（在微信进程内投递，通知卡片归属微信）。
     * 失败（通知权限被关等）时静默返回 false，配置页仍有横幅提示。
     */
    private static boolean postNotification(Context ctx, int added, int updated, int removed) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            StringBuilder text = new StringBuilder();
            if (added > 0) text.append("新增 ").append(added).append(" 个版本 ");
            if (updated > 0) text.append("变更 ").append(updated).append(" 项 ");
            if (removed > 0) text.append("远端移除 ").append(removed).append(" 项 ");
            text.append("· 点按查看更新内容");
            Notification.Builder builder = buildNotification(ctx, "wxcode 配置有更新", text.toString().trim());
            if (builder == null) return false;
            nm.notify(NOTIFICATION_ID, builder.build());
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 更新通知发送失败: " + t.getClass().getSimpleName() + " " + t.getMessage());
            return false;
        }
    }

    /** 通知点按后打开本实例的配置页（端口由 WxLoginHook 写入）。 */
    private static String configPageUrl() {
        int port = ServerContext.lastKnownPort > 0 ? ServerContext.lastKnownPort : ServerContext.MASTER_PORT;
        return "http://127.0.0.1:" + port + "/#update";
    }

    // ==================== 工具 ====================

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(ServerContext.SP_NAME, Context.MODE_PRIVATE);
    }

    private static String normalizeProxy(String proxy) {
        String p = proxy.trim();
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (!p.startsWith("http://") && !p.startsWith("https://")) p = "https://" + p;
        return p;
    }

    private static String nameOf(String channel) {
        if ("direct".equals(channel)) return "direct";
        try {
            return new URL(channel).getHost();
        } catch (Exception e) {
            return channel;
        }
    }

    private static String shortDigest(String digest) {
        return digest == null ? "" : digest.substring(0, Math.min(8, digest.length()));
    }

    private static String join(List<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private static String describe(Throwable t) {
        String msg = t.getMessage();
        return t.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }

    static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
    }

}
