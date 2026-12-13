package pt.haslab.alloywebapi;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.ast.Command;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;
import edu.mit.csail.sdg.translator.TranslateAlloyToKodkod;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SolutionManagerTest {
    @Test
    void removalClearsSessionAndStopsItsScheduler() throws Exception {
        var world = CompUtil.parseEverything_fromString(A4Reporter.NOP, "sig A {} run {} for 2");
        Command command = world.getAllCommands().get(0);
        A4Solution first = TranslateAlloyToKodkod.execute_command(
                A4Reporter.NOP, world.getAllReachableSigs(), command, new A4Options());
        String id = "expiry-" + UUID.randomUUID();
        try {
            SolutionManager.add(id, first, command, world.getAllFunc());
            Field field = SolutionManager.class.getDeclaredField("schedulers");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, ScheduledExecutorService> schedulers =
                    (Map<String, ScheduledExecutorService>) field.get(null);
            ScheduledExecutorService scheduler;
            synchronized (SolutionManager.class) {
                scheduler = schedulers.get(id);
            }
            assertNotNull(scheduler);
            // Exercise the cleanup path used by expiry without waiting ten minutes.
            SolutionManager.remove(id);
            assertFalse(SolutionManager.alive(id));
            assertTrue(scheduler.isShutdown());
            synchronized (SolutionManager.class) {
                for (String name : List.of("answers", "count", "commands", "skolems", "schedulers")) {
                    Field cache = SolutionManager.class.getDeclaredField(name);
                    cache.setAccessible(true);
                    assertFalse(((Map<?, ?>) cache.get(null)).containsKey(id), "Unreleased session entry: " + name);
                }
            }
        } finally {
            SolutionManager.remove(id);
        }
    }

    @Test
    void blockedEnumerationDoesNotBlockOtherSessions() throws Exception {
        var world = CompUtil.parseEverything_fromString(A4Reporter.NOP, "sig A {} run {} for 2");
        Command command = world.getAllCommands().get(0);
        A4Solution first = TranslateAlloyToKodkod.execute_command(
                A4Reporter.NOP, world.getAllReachableSigs(), command, new A4Options());
        String blockedId = "blocked-" + UUID.randomUUID();
        String otherId = "other-" + UUID.randomUUID();
        CountDownLatch enumerating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            SolutionManager.add(blockedId, first, command, world.getAllFunc());
            SolutionManager.add(otherId, first, command, world.getAllFunc());
            // Pause the enumeration path deterministically without depending
            // on a particular model taking a long time to solve.
            List<A4Solution> paused = new ArrayList<>(List.of(first)) {
                @Override
                public A4Solution get(int index) {
                    enumerating.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS))
                            throw new AssertionError("Enumeration was not released");
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    }
                    return super.get(index);
                }
            };
            Field field = SolutionManager.class.getDeclaredField("answers");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, List<A4Solution>> answers = (Map<String, List<A4Solution>>) field.get(null);
            synchronized (SolutionManager.class) {
                answers.put(blockedId, paused);
            }
            var enumeration = workers.submit(() -> {
                SolutionManager.next(blockedId);
                return null;
            });
            try {
                assertTrue(enumerating.await(5, TimeUnit.SECONDS));
                var otherSession = workers.submit(() -> {
                    assertTrue(SolutionManager.alive(otherId));
                    assertSame(first, SolutionManager.getSol(otherId));
                    assertEquals(0, SolutionManager.getCnt(otherId));
                    SolutionManager.remove(otherId);
                    assertFalse(SolutionManager.alive(otherId));
                    return true;
                });
                assertTrue(otherSession.get(2, TimeUnit.SECONDS));
                assertFalse(enumeration.isDone());
            } finally {
                release.countDown();
            }
            enumeration.get(5, TimeUnit.SECONDS);
            assertEquals(1, SolutionManager.getCnt(blockedId));
            assertSame(first, SolutionManager.getSol(blockedId, 0));
            assertNotNull(SolutionManager.getSol(blockedId, 1));
        } finally {
            release.countDown();
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
            SolutionManager.remove(blockedId);
            SolutionManager.remove(otherId);
        }
    }
}
