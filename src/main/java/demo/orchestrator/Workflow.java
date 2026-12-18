package demo.orchestrator;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A validated, acyclic graph of stages. */
public final class Workflow {
    private final Map<String, Stage> stages = new LinkedHashMap<>();

    public Workflow(List<Stage> definitions) {
        for (Stage stage : definitions) {
            if (stages.put(stage.id(), stage) != null) {
                throw new IllegalArgumentException("Duplicate stage: " + stage.id());
            }
        }
        for (Stage stage : definitions) {
            for (String dependency : stage.dependsOn()) {
                if (!stages.containsKey(dependency)) {
                    throw new IllegalArgumentException(stage.id() + " depends on unknown stage " + dependency);
                }
            }
        }
        var ordered = new HashSet<String>();
        var remaining = new ArrayList<>(definitions);
        while (!remaining.isEmpty()) {
            var ready = remaining.stream().filter(s -> ordered.containsAll(s.dependsOn())).toList();
            if (ready.isEmpty()) {
                throw new IllegalArgumentException("Dependency cycle among: "
                        + remaining.stream().map(Stage::id).toList());
            }
            ready.forEach(s -> ordered.add(s.id()));
            remaining.removeAll(ready);
        }
    }

    public List<Stage> stages() {
        return List.copyOf(stages.values());
    }
}
