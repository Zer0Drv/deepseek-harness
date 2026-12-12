package io.github.zer0drv.dsh.agent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Model;
import io.github.zer0drv.dsh.session.Sessions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class AgentTest {
    @TempDir Path dir;

    private Agent agent(Model model, int limit) {
        return new Agent(new Sessions(dir),model,"read-only",null,List.of(),limit);
    }

    private ArrayNode call(String name) {
        var blocks = MAPPER.createArrayNode();
        blocks.addObject().put("id","x").put("type","tool_use").put("name",name).putObject("input");
        return blocks;
    }

    @Test void unavailableToolGivesAnErrorToTheModelWithoutExecutingIt() throws Exception {
        var i = new AtomicInteger();
        Agent runtime = agent((system, messages, tools, out) -> {
            assertFalse(tools.toString().contains("\"bash\""));
            if (i.getAndIncrement() == 0) return call("bash");
            assertTrue(messages.at("/2/content/0/is_error").asBoolean());
            assertEquals("x",messages.at("/2/content/0/tool_use_id").asText());
            return new DemoModel().complete(system,messages,tools,out);
        }, 3);
        var events = new ArrayList<ObjectNode>();
        String id = runtime.create(dir);
        assertTrue(runtime.run(id,dir,"test",events::add).contains("unavailable"));
        assertEquals(4,runtime.history(id,dir).size());
        assertEquals("turn_end", events.getLast().get("phase").asText());
    }

    @Test void noPartialCommitOnIncompleteOrInvalidResponse() throws Exception {
        for (Model m : List.<Model>of(
                (s,h,t,out) -> { throw new IOException("disconnect"); },
                (s,h,t,out) -> call("list").addAll(call("list")),
                (s,h,t,out) -> call("list"))) {
            var runtime = agent(m,1);
            var id = runtime.create(dir);
            var events = new ArrayList<ObjectNode>();
            assertThrows(Exception.class,() -> runtime.run(id,dir,"test",events::add));
            assertTrue(runtime.history(id,dir).isEmpty());
            assertEquals("failed",events.getLast().at("/reason/kind").asText());
            assertFalse(events.stream().anyMatch(e -> e.path("type").asText().equals("tool_call")));
        }
    }

    @Test void cancellationUnblocksTheSession() throws Exception {
        var started = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var runtime = agent((s,h,t,out) -> {
            if (started.getCount() == 0) return new DemoModel().complete(s,h,t,out);
            started.countDown();
            Thread.sleep(10_000);
            throw new AssertionError();
        }, 3);
        String id = runtime.create(dir);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var task = pool.submit(() -> {
                try { return runtime.run(id,dir,"first",e -> {}); }
                finally { done.countDown(); }
            });
            assertTrue(started.await(5,TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class,() -> runtime.run(id,dir,"concurrent",e -> {}));
            task.cancel(true);
            assertTrue(done.await(5,TimeUnit.SECONDS));
            assertEquals("[Demo] later",runtime.run(id,dir,"later",e -> {}));
            assertEquals(2,runtime.history(id,dir).size());
        }
    }

    @Test void contextNeverKeepsOrphanedToolResults() {
        var old = MAPPER.createArrayNode();
        old.addObject().put("role","user").put("content","X".repeat(240_000));
        old.addObject().put("role","assistant").set("content",call("list"));
        old.addObject().put("role","user").putArray("content").addObject().put("type","tool_result");
        old.addObject().put("role","assistant").put("content","done");
        var latest = MAPPER.createArrayNode();
        latest.addObject().put("role","user").put("content","new");
        assertEquals(latest,Agent.context(old,latest));
    }
}
