import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** Usage: Merge &lt;out.jar&gt; &lt;in.jar&gt;...  The classes of several jars in one; where two have the same class, the first wins. */
public final class Merge {
    public static void main(String[] a) throws IOException {
        Map<String, byte[]> all = new TreeMap<>();
        for (int i = 1; i < a.length; i++)
            Zips.read(Path.of(a[i])).forEach((n, b) -> { if (n.endsWith(".class") && !n.startsWith("META-INF/") && !n.equals("module-info.class")) all.putIfAbsent(n, b); });
        Path out = Path.of(a[0]);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.write(out, Zips.jar(all));
        System.out.println(all.size());
    }
}
