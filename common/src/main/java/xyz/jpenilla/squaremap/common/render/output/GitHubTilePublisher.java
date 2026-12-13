package xyz.jpenilla.squaremap.common.render.output;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import xyz.jpenilla.squaremap.common.Logging;
import xyz.jpenilla.squaremap.common.config.Config;

/**
 * 把渲染好的瓦片批量提交到 GitHub。
 *
 * <p>设计要点：
 * <ul>
 *   <li>队列里只存文件路径，不持有图像，避免占用服务器内存；</li>
 *   <li>队列有上限，满了丢弃最旧的路径并打日志，绝不阻塞渲染线程；</li>
 *   <li>每 {@code batch} 张触发一次提交，用 Git Data API 一次 commit 推完；</li>
 *   <li>上传成功后可删除本地瓦片，节省磁盘。</li>
 * </ul>
 *
 * 配置全部来自环境变量：
 * SQUAREMAP_GITHUB_TOKEN / REPO / BRANCH / PATH / BATCH / DELETE
 */
public final class GitHubTilePublisher {
    private static volatile GitHubTilePublisher instance;

    private final String token;
    private final String repo;
    private final String branch;
    private final String basePath;
    private final int batch;
    private final boolean deleteAfterUpload;
    private Path tilesRoot;

    private final BlockingQueue<Path> queue = new LinkedBlockingQueue<>(20_000);
    private final AtomicInteger pending = new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong uploaded = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();
    private volatile long lastCommitAt = 0L;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "squaremap-github-publisher");
        t.setDaemon(true);
        return t;
    });
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .build();

    private GitHubTilePublisher(final String token, final String repo, final String branch,
                                final String basePath, final int batch, final boolean deleteAfterUpload) {
        this.token = token;
        this.repo = repo;
        this.branch = branch;
        this.basePath = basePath;
        this.batch = Math.max(1, batch);
        this.deleteAfterUpload = deleteAfterUpload;
    }

    /** 由 RegionImageSaveQueue 在瓦片写盘后调用。 */
    public static void accept(final Path file) {
        final GitHubTilePublisher publisher = instance();
        if (publisher == null) {
            return;
        }
        if (!publisher.queue.offer(file)) {
            publisher.queue.poll(); // 丢最旧的，保证不阻塞
            publisher.queue.offer(file);
            Logging.logger().warn("GitHub 瓦片队列已满，丢弃最旧的待上传文件");
        }
        if (publisher.pending.incrementAndGet() >= publisher.batch) {
            publisher.pending.set(0);
            publisher.executor.execute(publisher::drain);
        }
    }

    /** 启动时把已有瓦片全部入队（一次全量同步），由环境变量 SQUAREMAP_GITHUB_INITIAL_SYNC 控制。 */
    public static void initialize(final Path tilesDirectory) {
        final GitHubTilePublisher publisher = instance();
        if (publisher == null) {
            return;
        }
        publisher.tilesRoot = tilesDirectory;
        if (!Config.GITHUB_PUBLISHER_INITIAL_SYNC) {
            return;
        }
        try (var stream = Files.walk(tilesDirectory)) {
            stream.filter(Files::isRegularFile)
                .filter(f -> f.getFileName().toString().endsWith(".png"))
                .forEach(publisher.queue::offer);
        } catch (final IOException ex) {
            Logging.logger().warn("初始瓦片扫描失败", ex);
            return;
        }
        publisher.executor.execute(() -> {
            while (!publisher.queue.isEmpty()) {
                publisher.drain();
            }
        });
        Logging.logger().info("已安排初始瓦片全量同步");
    }

    /** /squaremap githubstatus 的输出。 */
    public static String describeStatus() {
        final GitHubTilePublisher p = instance();
        if (p == null) {
            return "GitHub 发布器未启用（config.yml settings.github-publisher.enabled）";
        }
        final String last = p.lastCommitAt == 0L ? "从未"
            : java.time.Instant.ofEpochMilli(p.lastCommitAt).toString();
        return "GitHub 发布器\n" +
            "已上传: " + p.uploaded.get() + " 张\n" +
            "待上传: " + p.queue.size() + " 张\n" +
            "失败次数: " + p.failures.get() + "\n" +
            "上次提交: " + last + "\n" +
            "批量: " + p.batch + " 张/次";
    }

    /** /squaremap githubsync：重新扫描本地瓦片并上传。 */
    public static String manualSync() {
        final GitHubTilePublisher p = instance();
        if (p == null) {
            return "GitHub 发布器未启用";
        }
        final Path root = p.tilesRoot;
        if (root == null || !Files.isDirectory(root)) {
            return "瓦片目录不可用";
        }
        int count = 0;
        try (var stream = Files.walk(root)) {
            for (final Path f : (Iterable<Path>) stream::iterator) {
                if (Files.isRegularFile(f) && f.getFileName().toString().endsWith(".png")) {
                    p.queue.offer(f);
                    count++;
                }
            }
        } catch (final IOException ex) {
            return "扫描失败: " + ex.getMessage();
        }
        p.executor.execute(() -> {
            while (!p.queue.isEmpty()) {
                p.drain();
            }
        });
        return "已排入 " + count + " 张瓦片，开始上传";
    }

    private static GitHubTilePublisher instance() {
        if (instance == null) {
            synchronized (GitHubTilePublisher.class) {
                if (instance == null) {
                    instance = create();
                }
            }
        }
        return instance;
    }

    private static GitHubTilePublisher create() {
        if (!Config.GITHUB_PUBLISHER_ENABLED) {
            return null;
        }
        final String token = Config.GITHUB_PUBLISHER_TOKEN;
        final String repo = Config.GITHUB_PUBLISHER_REPO;
        if (token == null || token.isBlank() || repo == null || repo.isBlank()) {
            Logging.logger().warn("github-publisher 已启用，但 token/repo 未配置");
            return null;
        }
        return new GitHubTilePublisher(
            token,
            repo,
            Config.GITHUB_PUBLISHER_BRANCH,
            Config.GITHUB_PUBLISHER_PATH,
            Config.GITHUB_PUBLISHER_BATCH,
            Config.GITHUB_PUBLISHER_DELETE
        );
    }

    private static String envOr(final String key, final String def) {
        final String v = System.getenv(key);
        return v == null || v.isBlank() ? def : v;
    }

    private void drain() {
        final List<Path> files = new ArrayList<>(this.batch);
        this.queue.drainTo(files, this.batch);
        if (files.isEmpty()) {
            return;
        }
        try {
            this.upload(files);
        } catch (final Throwable ex) {
            this.failures.incrementAndGet();
            Logging.logger().warn("GitHub 瓦片提交失败，保留本地文件重试", ex);
            // 放回队列，下一批再试
            for (final Path p : files) {
                if (Files.exists(p)) {
                    this.queue.offer(p);
                }
            }
        }
    }

    private void upload(final List<Path> files) throws IOException, InterruptedException {
        final JsonObject ref = this.get("/repos/" + this.repo + "/git/ref/heads/" + this.branch);
        final String commitSha = ref.getAsJsonObject("object").get("sha").getAsString();

        final JsonObject commit = this.get("/repos/" + this.repo + "/git/commits/" + commitSha);
        final String baseTree = commit.getAsJsonObject("tree").get("sha").getAsString();

        final JsonArray tree = new JsonArray();
        for (final Path file : files) {
            final String blobSha = this.createBlob(file);
            final JsonObject entry = new JsonObject();
            entry.addProperty("path", this.remotePath(file));
            entry.addProperty("mode", "100644");
            entry.addProperty("type", "blob");
            entry.addProperty("sha", blobSha);
            tree.add(entry);
        }

        final JsonObject treeReq = new JsonObject();
        treeReq.addProperty("base_tree", baseTree);
        treeReq.add("tree", tree);
        final String newTree = this.post("/repos/" + this.repo + "/git/trees", treeReq)
            .get("sha").getAsString();

        final JsonObject commitReq = new JsonObject();
        commitReq.addProperty("message", "squaremap: update " + files.size() + " tiles");
        commitReq.addProperty("tree", newTree);
        final JsonArray parents = new JsonArray();
        parents.add(commitSha);
        commitReq.add("parents", parents);
        final String newCommit = this.post("/repos/" + this.repo + "/git/commits", commitReq)
            .get("sha").getAsString();

        final JsonObject patch = new JsonObject();
        patch.addProperty("sha", newCommit);
        this.patch("/repos/" + this.repo + "/git/refs/heads/" + this.branch, patch);

        this.uploaded.addAndGet(files.size());
        this.lastCommitAt = System.currentTimeMillis();
        Logging.logger().info("GitHub 瓦片提交完成：{} 张", files.size());
        if (this.deleteAfterUpload) {
            for (final Path file : files) {
                Files.deleteIfExists(file);
            }
        }
    }

    private String createBlob(final Path file) throws IOException, InterruptedException {
        final JsonObject body = new JsonObject();
        body.addProperty("content", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
        body.addProperty("encoding", "base64");
        return this.post("/repos/" + this.repo + "/git/blobs", body).get("sha").getAsString();
    }

    private String remotePath(final Path file) {
        final String rel;
        if (this.tilesRoot != null) {
            rel = this.tilesRoot.relativize(file).toString().replace('\\', '/');
        } else {
            rel = file.getFileName().toString();
        }
        return this.basePath.isBlank() ? rel : this.basePath + "/" + rel;
    }

    private JsonObject get(final String path) throws IOException, InterruptedException {
        return this.send(HttpRequest.newBuilder(this.uri(path)).GET());
    }

    private JsonObject post(final String path, final JsonObject body) throws IOException, InterruptedException {
        return this.send(HttpRequest.newBuilder(this.uri(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
    }

    private JsonObject patch(final String path, final JsonObject body) throws IOException, InterruptedException {
        return this.send(HttpRequest.newBuilder(this.uri(path))
            .header("Content-Type", "application/json")
            .method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString())));
    }

    private JsonObject send(final HttpRequest.Builder builder) throws IOException, InterruptedException {
        final HttpRequest request = builder
            .header("Authorization", "Bearer " + this.token)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "squaremap-github-publisher")
            .build();
        final HttpResponse<String> response = this.http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("GitHub API " + response.statusCode() + ": " + response.body());
        }
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private URI uri(final String path) {
        return URI.create("https://api.github.com" + path);
    }
}