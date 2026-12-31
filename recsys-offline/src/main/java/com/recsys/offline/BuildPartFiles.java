package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.WRITE;

/** 受控构建目录中的不可变文件。每种格式只允许固定步骤和扩展名。 */
final class BuildPartFiles {
    enum Kind {
        VECTOR(".vec", Set.of("ITEM_VECTOR", "USER_VECTOR")),
        CF(".cf", Set.of("ITEM_CF", "USER_CF")),
        INDEX(".idx", Set.of("SWING", "HOT", "IDF_DOC", "IDF")),
        FEATURES(".features", Set.of("FEATURES")),
        SAMPLES(".csv", Set.of("SAMPLES", "SAMPLES_MT"));

        private final String suffix;
        private final Set<String> steps;
        Kind(String suffix, Set<String> steps) {
            this.suffix = suffix;
            this.steps = steps;
        }
    }

    private final Kind kind;
    private final Path root;
    private final String planId;

    /** 目录由部署端预先分配，不能从计划文件传入任意路径。 */
    BuildPartFiles(Path root, String planId, Kind kind) throws IOException {
        if (root == null || !root.isAbsolute() || !root.normalize().equals(root)
                || !Files.isDirectory(root, NOFOLLOW_LINKS) || !root.toRealPath().equals(root) || !digest(planId)) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        this.kind = kind;
        this.root = root;
        this.planId = planId;
    }

    /** 先完整写入再硬链接发布。并发者只能复用逐字节相同的文件。 */
    String write(String step, int part, byte[] raw) throws IOException {
        String prefix = prefix(step, part);
        ByteBuffer buffer = ByteBuffer.wrap(raw);
        String sha = JobRunService.hash(raw);
        Path target = root.resolve(prefix + sha + kind.suffix);
        Path temp = Files.createTempFile(root, "." + prefix, ".tmp");
        try {
            try (var out = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            try {
                Files.createLink(target, temp);
            } catch (FileAlreadyExistsException exists) {
                check(Arrays.equals(raw, bytes(target, raw.length)));
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return sha;
    }

    /** 对变长分片只读到上限，具体格式负责核验行数与尾部。 */
    byte[] read(String step, int part, String sha, int maximum) throws IOException {
        String prefix = prefix(step, part);
        check(digest(sha));
        var raw = bytes(root.resolve(prefix + sha + kind.suffix), maximum);
        check(JobRunService.hash(raw).equals(sha));
        return raw;
    }

    /** 平铺在同一受控目录内，避免拼接任何用户标识或可变子目录。 */
    private String prefix(String step, int part) throws IOException {
        if (step == null || !kind.steps.contains(step) || part < 0 || part >= 1024) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        check(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath().equals(root));
        return planId + "-" + step + "-" + part + "-";
    }

    /** 不跟随链接，严格限定读取上限。 */
    private static byte[] bytes(Path file, int length) throws IOException {
        check(Files.isRegularFile(file, NOFOLLOW_LINKS));
        try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            var raw = in.readNBytes(length + 1);
            check(raw.length <= length);
            return raw;
        }
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
