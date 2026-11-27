import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Enumeration;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 组装最终 APK：保留 aapt2 link 产出的资源与清单，追加 classes.dex 和 assets/www。
 *
 * <p>aapt2 在 Windows 上会把 {@code -A} 加入的 assets 写成反斜杠路径，
 * 而 Android 的 AssetManager 只认正斜杠，所以 assets 由这里自己写进 zip。
 */
public final class PackApk {

    private PackApk() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            System.err.println("用法: PackApk <base.apk> <dex目录> <assets根目录> <输出apk>");
            System.exit(2);
        }
        Path base = Paths.get(args[0]);
        Path dexDir = Paths.get(args[1]);
        Path assetsRoot = Paths.get(args[2]);
        Path output = Paths.get(args[3]);

        Path classesDex = dexDir.resolve("classes.dex");
        if (!Files.isRegularFile(classesDex)) {
            throw new IOException("缺少 " + classesDex);
        }
        if (!Files.isDirectory(assetsRoot)) {
            throw new IOException("缺少 assets 目录 " + assetsRoot);
        }

        try (ZipFile source = new ZipFile(base.toFile());
             OutputStream file = Files.newOutputStream(output);
             ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(file))) {

            Enumeration<? extends ZipEntry> entries = source.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                byte[] data = readAll(source.getInputStream(entry));
                writeEntry(zip, entry.getName(), data, entry.getMethod() == ZipEntry.STORED);
            }

            writeEntry(zip, "classes.dex", Files.readAllBytes(classesDex), false);
            addAssets(zip, assetsRoot, assetsRoot);
        }
    }

    private static void addAssets(ZipOutputStream zip, final Path root, Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                String relative = root.relativize(file).toString().replace('\\', '/');
                // APK 内的 assets 必须带 "assets/" 前缀，AssetManager 按这个路径查找
                writeEntry(zip, "assets/" + relative, Files.readAllBytes(file), false);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void writeEntry(ZipOutputStream zip, String name, byte[] data, boolean stored)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        if (stored) {
            CRC32 crc = new CRC32();
            crc.update(data);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            entry.setCompressedSize(data.length);
            entry.setCrc(crc.getValue());
        } else {
            entry.setMethod(ZipEntry.DEFLATED);
        }
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(8192);
        byte[] chunk = new byte[8192];
        int read;
        while ((read = input.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        input.close();
        return buffer.toByteArray();
    }
}
