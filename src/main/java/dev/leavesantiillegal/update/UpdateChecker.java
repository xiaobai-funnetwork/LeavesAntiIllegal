package dev.leavesantiillegal.update;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.leavesantiillegal.LeavesAntiIllegalPlugin;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.zip.ZipFile;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

/**
 * Checks GitHub Releases for a newer plugin build.
 *
 * <p>Network and file work always runs asynchronously. Notifications, plugin
 * replacement confirmation and restart scheduling are moved back to the Bukkit
 * main thread.
 */
public final class UpdateChecker {
    private static final String DEFAULT_REPOSITORY = "xiaobai-funnetwork/LeavesAntiIllegal";
    private static final String NOTIFY_PERMISSION = "antiillegal.notify";
    private static final long MAX_JAR_BYTES = 64L * 1024L * 1024L;

    private final LeavesAntiIllegalPlugin plugin;
    private final boolean enabled;
    private final boolean notifyConsole;
    private final boolean notifyAdmins;
    private final boolean autoInstall;
    private final boolean autoRestart;
    private final boolean backupBeforeInstall;
    private final String repository;
    private final String restartCommand;
    private final long checkIntervalTicks;
    private final long initialDelayTicks;
    private final long restartDelayTicks;
    private final int requestTimeoutSeconds;
    private final HttpClient httpClient;
    private final AtomicBoolean checking = new AtomicBoolean();
    private volatile boolean active;
    private volatile String installedVersion;
    private BukkitTask scheduledTask;

    public UpdateChecker(LeavesAntiIllegalPlugin plugin) {
        this.plugin = plugin;
        FileConfiguration config = plugin.getConfig();
        enabled = config.getBoolean("updates.enabled", true);
        notifyConsole = config.getBoolean("updates.notify-console", true);
        notifyAdmins = config.getBoolean("updates.notify-admins", true);
        autoInstall = config.getBoolean("updates.auto-install", false);
        autoRestart = config.getBoolean("updates.auto-restart", false);
        backupBeforeInstall = config.getBoolean("updates.backup-before-install", true);
        repository = sanitizeRepository(config.getString("updates.repository", DEFAULT_REPOSITORY));
        String configuredRestart = config.getString("updates.restart-command", "");
        restartCommand = configuredRestart == null ? "" : configuredRestart.trim();

        long intervalHours = Math.max(1L, config.getLong("updates.check-interval-hours", 6L));
        long delaySeconds = Math.max(5L, config.getLong("updates.check-delay-seconds", 60L));
        long restartSeconds = Math.max(10L, config.getLong("updates.restart-delay-seconds", 60L));
        requestTimeoutSeconds = (int) Math.max(5L, config.getLong("updates.request-timeout-seconds", 15L));
        checkIntervalTicks = intervalHours * 60L * 60L * 20L;
        initialDelayTicks = delaySeconds * 20L;
        restartDelayTicks = restartSeconds * 20L;
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(requestTimeoutSeconds))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public void start() {
        if (!enabled || active) {
            return;
        }
        active = true;
        scheduledTask = Bukkit.getScheduler().runTaskTimerAsynchronously(
                plugin,
                this::runScheduledCheck,
                initialDelayTicks,
                checkIntervalTicks
        );
    }

    public void stop() {
        active = false;
        if (scheduledTask != null) {
            scheduledTask.cancel();
            scheduledTask = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isChecking() {
        return checking.get();
    }

    public void checkNow(CommandSender requester) {
        if (!enabled) {
            send(requester, "&e[更新] 更新检查已在配置中关闭");
            return;
        }
        if (!active) {
            send(requester, "&e[更新] 更新检查尚未启动");
            return;
        }
        if (!checking.compareAndSet(false, true)) {
            send(requester, "&e[更新] 正在检查更新，请稍候");
            return;
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Optional<UpdateInfo> update = fetchLatest();
                if (update.isEmpty()) {
                    send(requester, "&a[更新] 当前已是最新版本 &f" + currentVersion());
                    return;
                }
                handleUpdate(update.get(), requester);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                log(Level.WARNING, "[更新] 更新检查被中断");
            } catch (Exception exception) {
                log(Level.WARNING, "[更新] 检查失败: " + exception.getMessage());
            } finally {
                checking.set(false);
            }
        });
    }

    private void runScheduledCheck() {
        if (!active || !checking.compareAndSet(false, true)) {
            return;
        }
        try {
            fetchLatest().ifPresent(update -> handleUpdate(update, null));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            log(Level.WARNING, "[更新] 自动检查失败: " + exception.getMessage());
        } finally {
            checking.set(false);
        }
    }

    private Optional<UpdateInfo> fetchLatest() throws IOException, InterruptedException {
        URI uri = URI.create("https://api.github.com/repos/" + repository + "/releases/latest");
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(requestTimeoutSeconds))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "LeavesAntiIllegal-UpdateChecker")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        if (response.statusCode() == 404) {
            throw new IOException("仓库或发布不存在，请检查 updates.repository");
        }
        if (response.statusCode() == 403) {
            throw new IOException("GitHub API 请求被限流，请稍后重试");
        }
        if (response.statusCode() != 200) {
            throw new IOException("GitHub API 返回 HTTP " + response.statusCode());
        }

        JsonObject release = JsonParser.parseString(response.body()).getAsJsonObject();
        String version = normalizeVersion(getString(release, "tag_name"));
        if (version.isEmpty() || !isNewer(version, currentVersion())) {
            return Optional.empty();
        }

        String downloadUrl = "";
        if (release.has("assets") && release.get("assets").isJsonArray()) {
            JsonArray assets = release.getAsJsonArray("assets");
            for (JsonElement element : assets) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject asset = element.getAsJsonObject();
                String name = getString(asset, "name").toLowerCase(Locale.ROOT);
                if (name.endsWith(".jar") && !name.contains("sources") && !name.contains("javadoc")) {
                    String candidate = getString(asset, "browser_download_url");
                    if (!candidate.isEmpty()) {
                        downloadUrl = candidate;
                        break;
                    }
                }
            }
        }
        return Optional.of(new UpdateInfo(
                version,
                downloadUrl,
                getString(release, "html_url")
        ));
    }

    private void handleUpdate(UpdateInfo update, CommandSender requester) {
        if (!active) {
            return;
        }
        if (update.version().equals(installedVersion)) {
            if (requester != null) {
                send(requester, "&e[更新] 新版本 " + update.version() + " 已安装，等待重启生效");
            }
            return;
        }
        String message = "发现新版本 " + update.version() + "（当前 " + currentVersion() + "）"
                + (update.releaseUrl().isEmpty() ? "" : "，发布页: " + update.releaseUrl());
        if (notifyConsole) {
            plugin.getLogger().info("[更新] " + message);
        }
        notifyRequesters(message, requester);
        if (!autoInstall) {
            log(Level.INFO, "[更新] 自动安装未启用，请手动下载并替换插件 JAR");
            return;
        }
        if (update.downloadUrl().isEmpty()) {
            log(Level.WARNING, "[更新] 发布中没有可下载的 JAR，自动安装已跳过");
            return;
        }
        installUpdate(update);
    }

    private void installUpdate(UpdateInfo update) {
        try {
            Path staged = download(update);
            if (!active) {
                return;
            }
            if (!replaceCurrentJar(staged)) {
                log(Level.WARNING, "[更新] 当前 JAR 无法直接替换，已保留新版本: " + staged
                        + "。请停服后手动替换，或使用支持热替换的服务端面板");
                return;
            }
            installedVersion = update.version();
            plugin.getLogger().info("[更新] 已安装 " + update.version() + "，重启后生效");
            if (autoRestart) {
                Bukkit.getScheduler().runTask(plugin, this::scheduleRestart);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log(Level.WARNING, "[更新] 自动安装被中断");
        } catch (Exception exception) {
            log(Level.WARNING, "[更新] 自动安装失败: " + exception.getMessage());
        }
    }

    private Path download(UpdateInfo update) throws IOException, InterruptedException {
        Path updateDirectory = plugin.getDataFolder().toPath().resolve("updates");
        Files.createDirectories(updateDirectory);
        Path temporary = updateDirectory.resolve("LeavesAntiIllegal-" + update.version() + ".jar.tmp");
        Path staged = updateDirectory.resolve("LeavesAntiIllegal-" + update.version() + ".jar");
        Files.deleteIfExists(temporary);

        URI downloadUri = URI.create(update.downloadUrl());
        if (!"https".equalsIgnoreCase(downloadUri.getScheme())) {
            throw new IOException("下载地址必须使用 HTTPS");
        }
        HttpRequest request = HttpRequest.newBuilder(downloadUri)
                .timeout(Duration.ofSeconds(requestTimeoutSeconds * 4L))
                .header("User-Agent", "LeavesAntiIllegal-UpdateChecker")
                .GET()
                .build();
        HttpResponse<Path> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofFile(temporary)
        );
        try {
            if (response.statusCode() != 200) {
                throw new IOException("下载返回 HTTP " + response.statusCode());
            }
            if (Files.size(temporary) > MAX_JAR_BYTES) {
                throw new IOException("下载文件超过 64 MiB 限制");
            }
            validateJar(temporary);
            try {
                Files.move(
                        temporary,
                        staged,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                );
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, staged, StandardCopyOption.REPLACE_EXISTING);
            }
            return staged;
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // Best-effort cleanup; the staged file remains available.
            }
        }
    }

    private void validateJar(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            if (zip.getEntry("plugin.yml") == null) {
                throw new IOException("下载文件缺少 plugin.yml");
            }
        }
    }

    private boolean replaceCurrentJar(Path staged) throws IOException {
        Path currentJar = plugin.getPluginFile().toPath();
        if (!Files.isRegularFile(currentJar)) {
            plugin.getLogger().warning("[更新] 当前插件不是以 JAR 方式加载，已跳过自动安装");
            return false;
        }
        if (backupBeforeInstall) {
            Path backupDirectory = plugin.getDataFolder().toPath().resolve("updates").resolve("backups");
            Files.createDirectories(backupDirectory);
            Path backup = backupDirectory.resolve(currentJar.getFileName());
            Files.copy(
                    currentJar,
                    backup,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.COPY_ATTRIBUTES
            );
            plugin.getLogger().info("[更新] 已备份当前 JAR: " + backup);
        }
        try {
            Files.move(
                    staged,
                    currentJar,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
            );
            return true;
        } catch (AtomicMoveNotSupportedException exception) {
            try {
                Files.move(staged, currentJar, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException fallback) {
                plugin.getLogger().log(Level.WARNING, "[更新] 替换运行中的 JAR 失败", fallback);
                return false;
            }
        } catch (IOException exception) {
            plugin.getLogger().log(Level.WARNING, "[更新] 替换运行中的 JAR 失败", exception);
            return false;
        }
    }

    private void scheduleRestart() {
        if (!active || !plugin.isEnabled()) {
            return;
        }
        long seconds = restartDelayTicks / 20L;
        plugin.getLogger().info("[更新] 服务器将在 " + seconds + " 秒后重启以应用新版本");
        broadcastAdmins("&e[更新] 服务器将在 " + seconds + " 秒后重启以应用新版本", null);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!active || !plugin.isEnabled()) {
                return;
            }
            if (!restartCommand.isEmpty()) {
                plugin.getLogger().info("[更新] 执行重启命令: " + restartCommand);
                if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), restartCommand)) {
                    plugin.getLogger().warning("[更新] 重启命令执行失败: " + restartCommand);
                }
            } else {
                plugin.getLogger().info("[更新] 正在关闭服务器；请确保面板或启动脚本会自动重启");
                Bukkit.shutdown();
            }
        }, restartDelayTicks);
    }

    private void notifyRequesters(String message, CommandSender requester) {
        if (requester != null) {
            send(requester, "&a[更新] &f" + message);
        }
        broadcastAdmins("&a[更新] &f" + message, requester);
    }

    private void broadcastAdmins(String message, CommandSender excluded) {
        if (!notifyAdmins || !active || !plugin.isEnabled()) {
            return;
        }
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, () -> broadcastAdmins(message, excluded));
            return;
        }
        String colored = LeavesAntiIllegalPlugin.colorize(message);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.equals(excluded) || !player.hasPermission(NOTIFY_PERMISSION)) {
                continue;
            }
            player.sendMessage(colored);
        }
    }

    private void send(CommandSender sender, String message) {
        if (sender == null) {
            return;
        }
        Runnable action = () -> {
            if (sender instanceof Player player && !player.isOnline()) {
                return;
            }
            sender.sendMessage(LeavesAntiIllegalPlugin.colorize(message));
        };
        if (Bukkit.isPrimaryThread()) {
            action.run();
        } else if (active && plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, action);
        }
    }

    private void log(Level level, String message) {
        if (active && plugin.isEnabled()) {
            plugin.getLogger().log(level, message);
        }
    }

    private String currentVersion() {
        return plugin.getDescription().getVersion();
    }

    private String sanitizeRepository(String value) {
        String candidate = value == null ? "" : value.trim();
        return candidate.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
                ? candidate
                : DEFAULT_REPOSITORY;
    }

    private String normalizeVersion(String version) {
        String normalized = version == null ? "" : version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()
                || normalized.contains("/")
                || normalized.contains("\\")
                || normalized.contains("..")
                || !normalized.matches("[0-9][0-9A-Za-z._+-]*")) {
            return "";
        }
        return normalized;
    }

    private boolean isNewer(String candidate, String current) {
        int[] candidateParts = parseVersion(candidate);
        int[] currentParts = parseVersion(current);
        int length = Math.max(candidateParts.length, currentParts.length);
        for (int index = 0; index < length; index++) {
            int candidatePart = index < candidateParts.length ? candidateParts[index] : 0;
            int currentPart = index < currentParts.length ? currentParts[index] : 0;
            if (candidatePart != currentPart) {
                return candidatePart > currentPart;
            }
        }
        return false;
    }

    private int[] parseVersion(String version) {
        String normalized = normalizeVersion(version);
        int separator = normalized.indexOf('-');
        if (separator >= 0) {
            normalized = normalized.substring(0, separator);
        }
        separator = normalized.indexOf('+');
        if (separator >= 0) {
            normalized = normalized.substring(0, separator);
        }
        List<Integer> parts = new ArrayList<>();
        for (String part : normalized.split("\\.")) {
            String digits = part.replaceAll("[^0-9].*$", "");
            if (digits.isEmpty()) {
                break;
            }
            try {
                parts.add(Integer.parseInt(digits));
            } catch (NumberFormatException exception) {
                break;
            }
        }
        return parts.stream().mapToInt(Integer::intValue).toArray();
    }

    private String getString(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive()
                ? object.get(key).getAsString()
                : "";
    }

    private record UpdateInfo(String version, String downloadUrl, String releaseUrl) {
    }
}
