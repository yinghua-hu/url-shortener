package demo.sdlc;

import demo.orchestrator.Stage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * The only stage with a lasting side effect: it publishes the verified files to a release
 * directory. The previous release is kept so that a failed smoke test, or a rollback of the run,
 * puts it back.
 */
final class ReleaseAgent implements Stage.Agent {
    private final Path dir;
    private final Path previous;
    private final boolean corrupt;
    private boolean replaced;

    /** @param corrupt writes a truncated copy of one file, to exercise the failure path */
    ReleaseAgent(Path dir, boolean corrupt) {
        this.dir = dir;
        this.previous = dir.resolveSibling(dir.getFileName() + ".previous");
        this.corrupt = corrupt;
    }

    @Override
    public synchronized String execute(Stage.Inputs inputs) throws IOException {
        Map<String, String> files = new TreeMap<>(Bundle.files(inputs.upstream().get("readiness")));
        restore(); // a retry starts from the last good release again
        if (Files.exists(dir)) {
            Bundle.deleteTree(previous);
            Files.move(dir, previous, StandardCopyOption.ATOMIC_MOVE);
        }
        replaced = true;
        if (corrupt) {
            String path = files.keySet().stream().filter(p -> p.endsWith("Main.java")).findFirst().orElseThrow();
            String text = files.get(path);
            files.put(path, text.substring(0, text.length() / 2));
        }
        Bundle.write(files, dir);
        return "released " + files.size() + " files to " + dir + ", digest " + digest(files);
    }

    @Override
    public synchronized void rollback(Stage.Inputs inputs) throws IOException {
        restore();
    }

    private void restore() throws IOException {
        if (!replaced) {
            return;
        }
        Bundle.deleteTree(dir);
        if (Files.exists(previous)) {
            Files.move(previous, dir, StandardCopyOption.ATOMIC_MOVE);
        }
        replaced = false;
    }

    private static String digest(Map<String, String> files) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            files.forEach((path, content) -> sha.update((path + "\n" + content).getBytes(StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(sha.digest()).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
