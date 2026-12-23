package com.ikram.apkbuild.git;

import android.content.Context;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.BranchTrackingStatus;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.TrackingRefUpdate;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Mesin Git berbasis JGit (pola yang sama dengan vcs-impl CodeAssist):
 * semua operasi berjalan in-process tanpa binary git, dan semua metode
 * di kelas ini BLOCKING — panggil dari thread latar, bukan UI thread.
 *
 * Sebelum operasi pertama, panggil {@link #installEnvironment(Context)}
 * sekali: di Android user.home adalah "/" yang tidak bisa ditulis dan
 * tidak ada binary git untuk membaca system config, jadi SystemReader
 * diganti agar semua config JGit tinggal di folder privat aplikasi.
 */
public class GitHelper {

    // ---- environment ---------------------------------------------------------

    private static boolean envInstalled = false;

    public static synchronized void installEnvironment(Context ctx) {
        if (envInstalled) return;
        final File dir = new File(ctx.getFilesDir(), "gitconfig");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final SystemReader delegate = SystemReader.getInstance();
        // Delegate meneruskan semua perilaku bawaan; yang diganti hanya lokasi
        // file config (user/system/jgit) agar tidak menyentuh user.home.
        SystemReader.setInstance(new SystemReader.Delegate(delegate) {
            @Override public FileBasedConfig openUserConfig(Config parent, FS fs) {
                return new FileBasedConfig(new File(dir, "userconfig"), fs);
            }
            @Override public FileBasedConfig openSystemConfig(Config parent, FS fs) {
                return new FileBasedConfig(new File(dir, "systemconfig"), fs);
            }
            @Override public FileBasedConfig openJGitConfig(Config parent, FS fs) {
                return new FileBasedConfig(new File(dir, "jgitconfig"), fs);
            }
        });
        envInstalled = true;
    }

    // ---- kredensial ----------------------------------------------------------

    /** Token GitHub dipakai sebagai password HTTP Basic (pola CodeAssist). */
    public static CredentialsProvider credentials(GitAccount account) {
        if (account == null || !account.hasToken()) return null;
        String user = account.username == null || account.username.trim().isEmpty()
                ? "x-access-token" : account.username.trim();
        return new UsernamePasswordCredentialsProvider(user, account.token.trim());
    }

    // ---- dasar repo ----------------------------------------------------------

    public static boolean isRepo(File dir) {
        return dir != null && new File(dir, ".git").exists();
    }

    public static Git open(File dir) throws IOException {
        return Git.open(dir);
    }

    public static Git init(File dir) throws GitAPIException {
        Git git = Git.init().setDirectory(dir).call();
        try {
            ensureGitignore(dir);
        } catch (IOException ignored) {
            // .gitignore bisa ditambah nanti; stageAll juga memastikannya
        }
        return git;
    }

    // ---- .gitignore & folder build ----------------------------------------------

    private static final String GITIGNORE_RULES =
            "# Output build tidak dilacak Git (dibuat/dirawat ApkBuild)\n"
            + "build/\n"
            + ".gradle/\n";

    /**
     * Memastikan .gitignore di akar proyek punya aturan yang mengabaikan
     * folder build di level mana pun (termasuk app/build tempat output APK
     * ApkBuild tinggal). File yang belum ada dibuat; yang sudah ada hanya
     * ditambahi bila aturan build-nya belum tercantum.
     */
    public static void ensureGitignore(File workTree) throws IOException {
        File f = new File(workTree, ".gitignore");
        if (!f.exists()) {
            Files.write(f.toPath(), GITIGNORE_RULES.getBytes(StandardCharsets.UTF_8));
            return;
        }
        String existing = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        for (String line : existing.split("\\R")) {
            String t = line.trim();
            if (t.equals("build/") || t.equals("/build/") || t.equals("app/build/")
                    || t.equals("**/build/") || t.equals("build")) {
                return; // sudah ada aturan build
            }
        }
        String sep = existing.endsWith("\n") || existing.isEmpty() ? "" : "\n";
        Files.write(f.toPath(), (existing + sep + "\n" + GITIGNORE_RULES)
                .getBytes(StandardCharsets.UTF_8));
    }

    /** True bila path index punya segmen folder "build" atau ".gradle". */
    private static boolean isBuildPath(String path) {
        for (String seg : path.split("/")) {
            if (seg.equals("build") || seg.equals(".gradle")) return true;
        }
        return false;
    }

    /**
     * Setara "git rm -r --cached build": mengeluarkan file-file di folder
     * build dari index (berhenti dilacak) TANPA menghapus file aslinya.
     * Perlu karena .gitignore saja tidak cukup untuk file yang sudah
     * terlanjur ter-commit. Mengembalikan jumlah file yang dikeluarkan.
     */
    public static int untrackBuildDirs(Git git) throws IOException {
        DirCache dc = git.getRepository().lockDirCache();
        try {
            int total = dc.getEntryCount();
            int kept = 0;
            DirCacheBuilder builder = dc.builder();
            for (int i = 0; i < total; i++) {
                DirCacheEntry e = dc.getEntry(i);
                if (!isBuildPath(e.getPathString())) {
                    builder.add(e);
                    kept++;
                }
            }
            if (kept == total) return 0;
            builder.finish();
            dc.write();
            dc.commit();
            return total - kept;
        } finally {
            dc.unlock();
        }
    }

    public static String currentBranch(Git git) throws IOException {
        return git.getRepository().getBranch();
    }

    public static String remoteUrl(Git git) {
        return git.getRepository().getConfig().getString("remote", "origin", "url");
    }

    /** Menambah/mengubah remote "origin" + pola fetch standarnya. */
    public static void setRemoteOrigin(Git git, String url) throws IOException {
        StoredConfig config = git.getRepository().getConfig();
        config.setString("remote", "origin", "url", url);
        config.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
        config.save();
    }

    // ---- status --------------------------------------------------------------

    public static class StatusInfo {
        public String branch = "";
        public int ahead = 0;
        public int behind = 0;
        public final List<String> staged = new ArrayList<>();
        public final List<String> unstaged = new ArrayList<>();
        public final List<String> untracked = new ArrayList<>();
        public final List<String> conflicts = new ArrayList<>();

        public boolean isClean() {
            return staged.isEmpty() && unstaged.isEmpty()
                    && untracked.isEmpty() && conflicts.isEmpty();
        }
        public int changedCount() {
            return staged.size() + unstaged.size() + untracked.size() + conflicts.size();
        }
    }

    public static StatusInfo status(Git git) throws Exception {
        StatusInfo info = new StatusInfo();
        // .gitignore dipastikan di sini juga (bukan cuma saat stage), supaya
        // folder build tidak pernah muncul di daftar perubahan sejak panel
        // Git dibuka — JGit membaca .gitignore dari working tree saat status
        // dihitung, jadi file build langsung tersaring dari daftar untracked.
        File workTree = git.getRepository().getWorkTree();
        if (workTree != null) {
            try {
                ensureGitignore(workTree);
            } catch (IOException ignored) {
                // gagal menulis .gitignore tidak boleh menggagalkan status
            }
        }
        info.branch = currentBranch(git);
        Status st = git.status().call();
        info.staged.addAll(st.getAdded());
        info.staged.addAll(st.getChanged());
        info.staged.addAll(st.getRemoved());
        info.unstaged.addAll(st.getModified());
        info.unstaged.addAll(st.getMissing());
        info.untracked.addAll(st.getUntracked());
        info.conflicts.addAll(st.getConflicting());
        if (info.branch != null) {
            BranchTrackingStatus ts = BranchTrackingStatus.of(git.getRepository(), info.branch);
            if (ts != null) {
                info.ahead = ts.getAheadCount();
                info.behind = ts.getBehindCount();
            }
        }
        return info;
    }

    // ---- operasi kerja ---------------------------------------------------------

    /**
     * Stage semua perubahan termasuk penghapusan file. Sebelumnya folder
     * build diamankan dulu: .gitignore dipastikan punya aturan build, dan
     * file build yang terlanjur terlacak dikeluarkan dari index — jadi
     * output build tidak pernah ikut ter-stage, ter-commit, atau ter-push.
     */
    public static void stageAll(Git git) throws Exception {
        File workTree = git.getRepository().getWorkTree();
        if (workTree != null) ensureGitignore(workTree);
        untrackBuildDirs(git);
        git.add().addFilepattern(".").call();
        git.add().setUpdate(true).addFilepattern(".").call();
    }

    /** Stage satu file (termasuk penghapusan). */
    public static void stageFile(Git git, String path) throws Exception {
        git.add().addFilepattern(path).call();
        git.add().setUpdate(true).addFilepattern(path).call();
    }

    /** Keluarkan satu file dari index, isi file tidak berubah. */
    public static void unstageFile(Git git, String path) throws Exception {
        git.reset().addPath(path).call();
    }

    /** Buang perubahan satu file: kembali ke versi HEAD; file baru dihapus. */
    public static void discardFile(Git git, String path) throws Exception {
        File f = new File(git.getRepository().getWorkTree(), path);
        try {
            git.checkout().addPath(path).call();
        } catch (Exception e) {
            if (f.exists()) f.delete();
        }
    }

    /** Discard semua perubahan sekaligus: reset hard + hapus untracked. */
    public static int discardAll(Git git) throws Exception {
        StatusInfo st = status(git);
        int n = st.staged.size() + st.unstaged.size() + st.untracked.size();
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).call();
        for (String path : st.untracked) {
            File f = new File(git.getRepository().getWorkTree(), path);
            if (f.exists()) f.delete();
        }
        return n;
    }

    /** Daftar branch lokal + remote (tanpa duplikat), branch aktif pertama. */
    public static java.util.List<String> listBranches(Git git) throws Exception {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        String cur = currentBranch(git);
        if (cur != null) out.add(cur);
        for (org.eclipse.jgit.lib.Ref r : git.branchList()
                .setListMode(org.eclipse.jgit.api.ListBranchCommand.ListMode.ALL).call()) {
            String name = r.getName()
                    .replace("refs/heads/", "")
                    .replace("refs/remotes/origin/", "");
            if (!name.equals("HEAD")) out.add(name);
        }
        return new java.util.ArrayList<>(out);
    }

    /** Pindah branch; buat branch lokal dari origin bila belum ada. */
    public static String checkoutBranch(Git git, String name) throws Exception {
        boolean local = git.getRepository().exactRef("refs/heads/" + name) != null;
        org.eclipse.jgit.api.CheckoutCommand co = git.checkout().setName(name);
        if (!local) {
            co.setCreateBranch(true)
              .setStartPoint("origin/" + name)
              .setUpstreamMode(org.eclipse.jgit.api.CreateBranchCommand.SetupUpstreamMode.TRACK);
        }
        co.call();
        return name;
    }

    public static void commit(Git git, String message, GitAccount account) throws GitAPIException {
        String name = account != null && !account.name.trim().isEmpty()
                ? account.name.trim() : "ApkBuild";
        String email = account != null && !account.email.trim().isEmpty()
                ? account.email.trim() : "apkbuild@localhost";
        git.commit()
                .setMessage(message)
                .setAuthor(name, email)
                .setCommitter(name, email)
                .call();
    }

    /**
     * Push branch aktif ke origin. RefSpec ditulis eksplisit (branch lokal ->
     * branch remote se-nama) karena branch baru belum punya upstream; setelah
     * berhasil, upstream dicatat ke config seperti yang dilakukan CodeAssist.
     */
    public static String push(Git git, GitAccount account, ProgressMonitor pm) throws Exception {
        String branch = currentBranch(git);
        if (branch == null) throw new IOException("HEAD detached, tidak ada branch untuk push");
        Ref ref = git.getRepository().exactRef("refs/heads/" + branch);
        if (ref == null || ref.getObjectId() == null) {
            throw new IOException("Branch " + branch + " belum punya commit");
        }
        Iterable<PushResult> results = git.push()
                .setRemote("origin")
                .setRefSpecs(new RefSpec("refs/heads/" + branch + ":refs/heads/" + branch))
                .setCredentialsProvider(credentials(account))
                .setProgressMonitor(pm != null ? pm : NullProgressMonitor.INSTANCE)
                .setTimeout(120)
                .call();
        StringBuilder sb = new StringBuilder();
        for (PushResult r : results) {
            for (RemoteRefUpdate u : r.getRemoteUpdates()) {
                sb.append(u.getRemoteName()).append(": ").append(u.getStatus());
                if (u.getMessage() != null) sb.append(" (").append(u.getMessage()).append(")");
                sb.append('\n');
                if (u.getStatus() != RemoteRefUpdate.Status.OK
                        && u.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE) {
                    throw new IOException("Push ditolak: " + u.getRemoteName() + " "
                            + u.getStatus() + (u.getMessage() != null ? " — " + u.getMessage() : ""));
                }
            }
        }
        recordUpstream(git, branch);
        return sb.toString().trim();
    }

    /**
     * Fetch saja (tanpa merge): mengambil ref & objek terbaru dari origin
     * dan memperbarui angka ahead/behind. Working tree tidak disentuh.
     */
    public static String fetch(Git git, GitAccount account, ProgressMonitor pm) throws Exception {
        FetchResult result = git.fetch()
                .setRemote("origin")
                .setCredentialsProvider(credentials(account))
                .setProgressMonitor(pm != null ? pm : NullProgressMonitor.INSTANCE)
                .setTimeout(120)
                .call();
        int updates = 0;
        for (TrackingRefUpdate u : result.getTrackingRefUpdates()) {
            if (u.getResult() != RefUpdate.Result.NO_CHANGE) {
                updates++;
            }
        }
        return updates == 0
                ? "Fetch selesai — tidak ada perubahan baru di remote"
                : "Fetch selesai — " + updates + " ref diperbarui dari remote";
    }

    public static String pull(Git git, GitAccount account, ProgressMonitor pm) throws Exception {
        String branch = currentBranch(git);
        PullResult result = git.pull()
                .setRemote("origin")
                .setRemoteBranchName(branch)
                .setCredentialsProvider(credentials(account))
                .setProgressMonitor(pm != null ? pm : NullProgressMonitor.INSTANCE)
                .setTimeout(120)
                .call();
        if (!result.isSuccessful()) {
            throw new IOException("Pull tidak berhasil: "
                    + (result.getMergeResult() != null
                        ? result.getMergeResult().getMergeStatus().toString() : "gagal"));
        }
        if (branch != null) recordUpstream(git, branch);
        return "Pull selesai";
    }

    private static void recordUpstream(Git git, String branch) {
        try {
            StoredConfig config = git.getRepository().getConfig();
            if (config.getString("branch", branch, "remote") == null) {
                config.setString("branch", branch, "remote", "origin");
                config.setString("branch", branch, "merge", "refs/heads/" + branch);
                config.save();
            }
        } catch (Exception ignored) {
            // upstream hanya kenyamanan untuk ahead/behind; gagal mencatat bukan fatal
        }
    }

    // ---- riwayat commit -----------------------------------------------------------

    public static class CommitInfo {
        public String hash = "";
        public String shortHash = "";
        public String title = "";
        public String author = "";
        public long timeSeconds = 0;
        /** Statistik diff terhadap commit induk pertama (gaya +X −Y CodeAssist). */
        public int additions = 0;
        public int deletions = 0;
        public int filesChanged = 0;
    }

    private static org.eclipse.jgit.treewalk.CanonicalTreeParser treeParser(
            org.eclipse.jgit.lib.Repository repo, ObjectId treeId) throws IOException {
        org.eclipse.jgit.treewalk.CanonicalTreeParser p =
                new org.eclipse.jgit.treewalk.CanonicalTreeParser();
        try (org.eclipse.jgit.lib.ObjectReader reader = repo.newObjectReader()) {
            p.reset(reader, treeId);
        }
        return p;
    }

    /** {tambahan, hapusan, jumlah file} dari diff dua tree; file biner dihitung 0/0. */
    private static int[] diffStats(org.eclipse.jgit.lib.Repository repo,
                                   org.eclipse.jgit.treewalk.AbstractTreeIterator oldTree,
                                   org.eclipse.jgit.treewalk.AbstractTreeIterator newTree)
            throws IOException {
        int adds = 0, dels = 0, files = 0;
        try (org.eclipse.jgit.diff.DiffFormatter fmt = new org.eclipse.jgit.diff.DiffFormatter(
                org.eclipse.jgit.util.io.DisabledOutputStream.INSTANCE)) {
            fmt.setRepository(repo);
            fmt.setDetectRenames(true);
            for (org.eclipse.jgit.diff.DiffEntry e : fmt.scan(oldTree, newTree)) {
                files++;
                for (org.eclipse.jgit.diff.Edit edit : fmt.toFileHeader(e).toEditList()) {
                    adds += edit.getEndB() - edit.getBeginB();
                    dels += edit.getEndA() - edit.getBeginA();
                }
            }
        }
        return new int[]{adds, dels, files};
    }

    /**
     * Daftar commit terbaru (paling baru dulu), maksimal maxCount, lengkap
     * dengan statistik +X −Y per commit. Repo yang belum punya commit
     * menghasilkan daftar kosong.
     */
    public static List<CommitInfo> log(Git git, int maxCount) throws Exception {
        List<CommitInfo> out = new ArrayList<>();
        if (isUnborn(git)) return out;
        org.eclipse.jgit.lib.Repository repo = git.getRepository();
        try (org.eclipse.jgit.revwalk.RevWalk walk =
                     new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            org.eclipse.jgit.revwalk.RevCommit start =
                    walk.parseCommit(repo.resolve(Constants.HEAD));
            walk.markStart(start);
            int n = 0;
            for (org.eclipse.jgit.revwalk.RevCommit c : walk) {
                if (n++ >= maxCount) break;
                CommitInfo info = new CommitInfo();
                info.hash = c.getId().name();
                info.shortHash = c.getId().abbreviate(7).name();
                info.title = c.getShortMessage();
                if (c.getAuthorIdent() != null) info.author = c.getAuthorIdent().getName();
                info.timeSeconds = c.getCommitTime();
                org.eclipse.jgit.treewalk.CanonicalTreeParser newTree =
                        treeParser(repo, c.getTree().getId());
                org.eclipse.jgit.treewalk.CanonicalTreeParser oldTree;
                if (c.getParentCount() > 0) {
                    org.eclipse.jgit.revwalk.RevCommit parent =
                            walk.parseCommit(c.getParent(0).getId());
                    oldTree = treeParser(repo, parent.getTree().getId());
                } else {
                    oldTree = new org.eclipse.jgit.treewalk.CanonicalTreeParser();
                }
                int[] stats = diffStats(repo, oldTree, newTree);
                info.additions = stats[0];
                info.deletions = stats[1];
                info.filesChanged = stats[2];
                out.add(info);
            }
        }
        return out;
    }

    public static class CommitDetail {
        public CommitInfo info = new CommitInfo();
        public String fullMessage = "";
        public String diff = "";
    }

    /** Rincian satu commit: pesan lengkap + statistik + teks diff (dipotong bila raksasa). */
    public static CommitDetail commitDetail(Git git, String hash) throws Exception {
        org.eclipse.jgit.lib.Repository repo = git.getRepository();
        ObjectId id = repo.resolve(hash);
        if (id == null) throw new IOException("Commit tidak ditemukan: " + hash);
        CommitDetail detail = new CommitDetail();
        try (org.eclipse.jgit.revwalk.RevWalk walk =
                     new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            org.eclipse.jgit.revwalk.RevCommit c = walk.parseCommit(id);
            detail.info.hash = c.getId().name();
            detail.info.shortHash = c.getId().abbreviate(7).name();
            detail.info.title = c.getShortMessage();
            if (c.getAuthorIdent() != null) detail.info.author = c.getAuthorIdent().getName();
            detail.info.timeSeconds = c.getCommitTime();
            detail.fullMessage = c.getFullMessage();
            org.eclipse.jgit.treewalk.CanonicalTreeParser newTree =
                    treeParser(repo, c.getTree().getId());
            org.eclipse.jgit.treewalk.CanonicalTreeParser oldTree;
            if (c.getParentCount() > 0) {
                org.eclipse.jgit.revwalk.RevCommit parent =
                        walk.parseCommit(c.getParent(0).getId());
                oldTree = treeParser(repo, parent.getTree().getId());
            } else {
                oldTree = new org.eclipse.jgit.treewalk.CanonicalTreeParser();
            }
            int[] stats = diffStats(repo, oldTree, newTree);
            detail.info.additions = stats[0];
            detail.info.deletions = stats[1];
            detail.info.filesChanged = stats[2];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (org.eclipse.jgit.diff.DiffFormatter fmt =
                         new org.eclipse.jgit.diff.DiffFormatter(out)) {
                fmt.setRepository(repo);
                fmt.setContext(3);
                fmt.setDetectRenames(true);
                fmt.format(oldTree, newTree);
            }
            String text = out.toString("UTF-8");
            int cap = 150_000;
            if (text.length() > cap) {
                text = text.substring(0, cap)
                        + "\n\n… (diff dipotong — terlalu besar untuk ditampilkan utuh)";
            }
            detail.diff = text;
        }
        return detail;
    }

    // ---- sinkronisasi repo lokal kosong dengan remote ----------------------------

    /** True bila branch aktif belum punya commit sama sekali (repo baru init). */
    public static boolean isUnborn(Git git) throws IOException {
        return git.getRepository().resolve(Constants.HEAD) == null;
    }

    /**
     * Nama branch utama di origin, ditebak dari ref yang sudah ter-fetch:
     * origin/HEAD bila ada, kalau tidak "main", lalu "master".
     */
    public static String remoteMainBranch(Git git) throws IOException {
        org.eclipse.jgit.lib.Repository repo = git.getRepository();
        Ref head = repo.exactRef("refs/remotes/origin/HEAD");
        if (head != null && head.getTarget() != null) {
            String name = head.getTarget().getName();
            if (name.startsWith("refs/remotes/origin/")) {
                return name.substring("refs/remotes/origin/".length());
            }
        }
        String cur = repo.getBranch();
        if (cur != null && repo.exactRef("refs/remotes/origin/" + cur) != null) return cur;
        if (repo.exactRef("refs/remotes/origin/master") != null) return "master";
        if (repo.exactRef("refs/remotes/origin/main") != null) return "main";
        if (repo.exactRef("refs/remotes/origin/master") != null) return "master";
        return null;
    }

    /**
     * Menyamakan repo lokal yang masih kosong (belum ada commit) dengan
     * remote: fetch, buat branch lokal dari origin/<branch utama>, arahkan
     * HEAD ke sana, lalu reset --hard. File yang isinya beda dari versi
     * remote DIGANTI versi remote; file yang hanya ada di lokal (belum
     * terlacak) tidak disentuh. Hanya aman untuk repo tanpa commit lokal —
     * pemanggil wajib memeriksa {@link #isUnborn} dulu.
     */
    public static String syncToRemote(Git git, GitAccount account, ProgressMonitor pm)
            throws Exception {
        fetch(git, account, pm);
        org.eclipse.jgit.lib.Repository repo = git.getRepository();
        String branch = remoteMainBranch(git);
        if (branch == null) {
            throw new IOException("Remote tidak punya branch main/master yang bisa diikuti");
        }
        ObjectId remoteTip = repo.resolve("refs/remotes/origin/" + branch);
        if (remoteTip == null) {
            throw new IOException("Tidak bisa membaca origin/" + branch + " setelah fetch");
        }
        RefUpdate branchUpdate = repo.updateRef("refs/heads/" + branch);
        branchUpdate.setNewObjectId(remoteTip);
        branchUpdate.setForceUpdate(true);
        branchUpdate.update();
        repo.updateRef(Constants.HEAD).link("refs/heads/" + branch);
        git.reset()
                .setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD)
                .setRef("refs/remotes/origin/" + branch)
                .call();
        recordUpstream(git, branch);
        return "Tersinkron ke origin/" + branch
                + " — riwayat GitHub diambil, status sekarang dibandingkan dengan commit itu";
    }

    // ---- clone -----------------------------------------------------------------

    public interface ProgressListener {
        void onProgress(String task, int done, int total);
    }

    /** Bungkus ProgressListener sederhana menjadi ProgressMonitor JGit. */
    public static ProgressMonitor monitor(final ProgressListener listener) {
        if (listener == null) return NullProgressMonitor.INSTANCE;
        return new ProgressMonitor() {
            private String task = "";
            private int total = 0;
            @Override public void start(int totalTasks) { }
            @Override public void beginTask(String title, int totalWork) {
                task = title == null ? "" : title;
                total = totalWork;
                listener.onProgress(task, 0, total);
            }
            @Override public void update(int completed) { listener.onProgress(task, completed, total); }
            @Override public void endTask() { }
            @Override public boolean isCancelled() { return false; }
            @Override public void showDuration(boolean enabled) { }
        };
    }

    /**
     * Clone repo ke folder target (folder harus belum ada / kosong).
     * Repo hasil clone ditutup sebelum kembali; buka lagi dengan {@link #open}.
     */
    public static void cloneRepo(String url, File dir, GitAccount account,
                                 ProgressListener listener) throws Exception {
        Git git = Git.cloneRepository()
                .setURI(url)
                .setDirectory(dir)
                .setCredentialsProvider(credentials(account))
                .setProgressMonitor(monitor(listener))
                .setTimeout(120)
                .call();
        git.close();
    }

    /** Pesan error paling spesifik dari rantai penyebab, agar enak dibaca user. */
    public static String friendlyError(Throwable e) {
        Throwable best = e;
        String msg = null;
        while (best != null) {
            if (best.getMessage() != null && !best.getMessage().trim().isEmpty()) {
                msg = best.getMessage().trim();
            }
            best = best.getCause();
        }
        if (msg == null) msg = e.getClass().getSimpleName();
        if (msg.contains("Auth fail") || msg.contains("not authorized")
                || msg.contains("401") || msg.contains("403")) {
            msg += "\n\nAutentikasi gagal — cek username & token di menu Akun Git "
                    + "(token butuh scope 'repo').";
        }
        return msg;
    }
}
