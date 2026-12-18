package demo.sdlc;

import demo.orchestrator.Stage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Returns a stored output instead of calling a model, so the whole workflow runs with no API key
 * and gives the same result every time. The stored outputs are fixtures written by hand; they
 * are not transcripts of model calls.
 */
final class ReplayAgent {
    private ReplayAgent() {
    }

    /** A markdown document. */
    static Stage.Agent text(Path file) {
        return inputs -> Files.readString(require(file));
    }

    /** Like {@link #text} but also applies a later change to the requirement, so re-planning can be shown. */
    static Stage.Agent requirements(Path file) {
        return inputs -> {
            String text = Files.readString(require(file));
            int at = inputs.requirement().indexOf(Sdlc.AMENDMENT);
            return at < 0 ? text : text + "\n\n## Amendment\n" + inputs.requirement().substring(at + Sdlc.AMENDMENT.length());
        };
    }

    /** All files below a directory, as a bundle. */
    static Stage.Agent bundle(Path dir) {
        return inputs -> {
            if (!Files.isDirectory(dir)) {
                throw new IOException("no recorded output at " + dir);
            }
            return Bundle.toJson(Bundle.read(dir));
        };
    }

    private static Path require(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("no recorded output at " + file);
        }
        return file;
    }
}
