package pt.haslab.alloywebapi;

import edu.mit.csail.sdg.alloy4.Err;
import edu.mit.csail.sdg.ast.Command;
import edu.mit.csail.sdg.ast.Func;
import edu.mit.csail.sdg.translator.A4Solution;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class SolutionManager {
    private static final Logger LOGGER = Logger.getLogger(SolutionManager.class);
    private static final int TIMEOUT_SECONDS = 600;
    private static final Map<String, List<A4Solution>> answers = new HashMap<>();
    private static final Map<String, Integer> count = new HashMap<>();
    private static final Map<String, Command> commands = new HashMap<>();
    private static final Map<String, Iterable<Func>> skolems = new HashMap<>();
    private static final Map<String, ScheduledExecutorService> schedulers = new HashMap<>();

    private SolutionManager() {}

    static synchronized boolean alive(String sessionId) {
        return answers.containsKey(sessionId);
    }

    static synchronized void add(String sessionId, A4Solution answer, Command command, Iterable<Func> sessionSkolems) {
        answers.put(sessionId, new ArrayList<>(List.of(answer)));
        count.put(sessionId, 0);
        commands.put(sessionId, command);
        skolems.put(sessionId, sessionSkolems);
        LOGGER.infof("Opening session for %s, now active: %d, will live for %d", sessionId, answers.size(), TIMEOUT_SECONDS);
        logResources();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.schedule(() -> remove(sessionId), TIMEOUT_SECONDS, TimeUnit.SECONDS);
        schedulers.put(sessionId, scheduler);
    }

    static synchronized void remove(String sessionId) {
        answers.remove(sessionId);
        count.remove(sessionId);
        commands.remove(sessionId);
        skolems.remove(sessionId);
        LOGGER.infof("Closing session for %s, now active: %d", sessionId, answers.size());
        logResources();
        ScheduledExecutorService scheduler = schedulers.remove(sessionId);
        if (scheduler != null) scheduler.shutdownNow();
    }

    private static void logResources() {
        Runtime runtime = Runtime.getRuntime();
        long usedMB = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024;
        LOGGER.debugf("Memory used: %dmb.", usedMB);
        LOGGER.debugf("Number of active threads: %d", Thread.activeCount());
    }

    static synchronized A4Solution getSol(String sessionId) {
        List<A4Solution> solutions = answers.get(sessionId);
        return solutions.get(solutions.size() - 1);
    }

    static synchronized A4Solution getSol(String sessionId, int index) {
        return answers.get(sessionId).get(index);
    }

    static synchronized int getCnt(String sessionId) { return count.get(sessionId); }
    static synchronized Command getCommand(String sessionId) { return commands.get(sessionId); }
    static synchronized Iterable<Func> getSkolem(String sessionId) { return skolems.get(sessionId); }

    static void next(String sessionId) throws Err {
        List<A4Solution> solutions;
        synchronized (SolutionManager.class) {
            solutions = answers.get(sessionId);
        }
        // Serialize enumeration within this session, not across all sessions.
        synchronized (solutions) {
            A4Solution next = solutions.get(solutions.size() - 1).next();
            synchronized (SolutionManager.class) {
                // Do not publish an answer into an expired or replaced session.
                if (answers.get(sessionId) != solutions) return;
                solutions.add(next);
                count.put(sessionId, count.get(sessionId) + 1);
            }
        }
    }
}
