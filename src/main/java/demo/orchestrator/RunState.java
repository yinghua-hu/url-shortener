package demo.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** State that survives restarts, so a paused run can resume and re-plan. */
public final class RunState {
    public enum Status { SUCCEEDED, AWAITING_APPROVAL, FAILED, ROLLED_BACK }

    /** @param inputHash identifies the inputs this status applies to */
    public record StageState(Status status, String inputHash, String output) {
    }

    /** Public fields keep JSON mapping trivial. */
    public static final class Data {
        public Map<String, StageState> stages = new LinkedHashMap<>();
        /** stage id to the input hash a human approved */
        public Map<String, String> approvals = new LinkedHashMap<>();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;
    private final Data data;

    public RunState(Path directory) {
        this.file = directory.resolve("state.json");
        try {
            Files.createDirectories(directory);
            this.data = Files.exists(file) ? JSON.readValue(file.toFile(), Data.class) : new Data();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized StageState stage(String id) {
        return data.stages.get(id);
    }

    public synchronized void put(String id, StageState state) {
        data.stages.put(id, state);
        save();
    }

    public synchronized boolean isApproved(String id, String inputHash) {
        return inputHash.equals(data.approvals.get(id));
    }

    synchronized void recordApproval(String id, String inputHash) {
        data.approvals.put(id, inputHash);
        save();
    }

    /** Write then rename, so a crash never leaves a half-written state file. */
    private void save() {
        try {
            Path temp = file.resolveSibling("state.json.tmp");
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), data);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
