package io.github.zer0drv.dsh.workflow;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowTest {
    private final CountDownLatch pair = new CountDownLatch(2);
    private final Harness runtime = new Harness() {
        public String create(Path cwd) { return UUID.randomUUID().toString(); }
        public ArrayNode list(Path cwd) { throw new UnsupportedOperationException(); }
        public ArrayNode history(String id, Path cwd) { throw new UnsupportedOperationException(); }
        public String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events) throws Exception {
            pair.countDown();
            assertTrue(pair.await(3,TimeUnit.SECONDS));
            if (prompt.equals("fail")) throw new IllegalStateException("child failure");
            if (prompt.equals("slow")) Thread.sleep(50);
            return prompt;
        }
    };
    private final Workflow workflow = new Workflow(runtime, Path.of("."), 2);

    @Test void concurrentOrderedPhases() throws Exception {
        var input = MAPPER.createObjectNode();
        var phases = input.putArray("phases");
        phases.addArray().add("slow").add("fast");
        phases.addArray().add("join");
        var output = MAPPER.readTree(workflow.execute(input));
        assertEquals(3, output.get("agentsStarted").asInt());
        assertEquals("slow",output.at("/phases/0/0/text").asText());
        assertTrue(output.at("/phases/1/0/text").asText().contains("fast"));
    }

    @Test void rejectsEmptyBeforeDispatchAndStopsOnFailure() {
        var input = MAPPER.createObjectNode();
        var phase = input.putArray("phases").addArray().add("slow").add("");
        assertThrows(IllegalArgumentException.class, () -> workflow.execute(input));
        assertEquals(2,pair.getCount());
        phase.set(1,MAPPER.getNodeFactory().textNode("fail"));
        assertThrows(IllegalStateException.class, () -> workflow.execute(input));
    }
}
