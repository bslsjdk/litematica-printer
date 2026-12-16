package me.aleksilassila.litematica.printer.search;

import me.aleksilassila.litematica.printer.enums.IterationOrderType;
import me.aleksilassila.litematica.printer.enums.RadiusShapeType;
import me.aleksilassila.litematica.printer.printer.PrinterBox;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.PriorityBlockingQueue;

// 全模块共用的异步搜索管线：主线程提交任务，工作线程扫描，主线程从队列消费
public final class SearchScheduler {
    private static final boolean CI_DIAGNOSTICS = Boolean.getBoolean("litematica.printer.ciDiagnostics");
    public static final SearchScheduler INSTANCE = new SearchScheduler();

    private static final int TILE_EDGE = 16;

    private final ExecutorService scheduler =
            Executors.newSingleThreadExecutor(daemon("Printer-Search-Scheduler"));
    private final Map<String, PositionQueue> queues = new ConcurrentHashMap<>();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Map<String, ScanCounters> scanCounters = new ConcurrentHashMap<>();

    private ExecutorService workers;
    private int workerCount;

    private SearchScheduler() {
    }

    public boolean isBusy() {
        return busy.get();
    }

    /** Snapshot of the most recent asynchronous scan round for one module. */
    public ScanDiagnostics getDiagnostics(String moduleId) {
        ScanCounters counters = scanCounters.get(moduleId);
        PositionQueue queue = queues.get(moduleId);
        return counters == null
                ? new ScanDiagnostics(0, 0, 0, 0, 0, 0, queue == null ? 0 : queue.size(), busy.get())
                : counters.snapshot(queue == null ? 0 : queue.size(), busy.get());
    }

    public record ScanDiagnostics(
            long scanned,
            long outOfRange,
            long outsideWorkspace,
            long alreadyCorrect,
            long candidateErrors,
            long candidatesFound,
            int queued,
            boolean busy
    ) {
    }

    private static final class ScanCounters {
        private final LongAdder scanned = new LongAdder();
        private final LongAdder outOfRange = new LongAdder();
        private final LongAdder outsideWorkspace = new LongAdder();
        private final LongAdder alreadyCorrect = new LongAdder();
        private final LongAdder candidateErrors = new LongAdder();
        private final LongAdder candidatesFound = new LongAdder();

        ScanDiagnostics snapshot(int queued, boolean busy) {
            return new ScanDiagnostics(scanned.sum(), outOfRange.sum(), outsideWorkspace.sum(),
                    alreadyCorrect.sum(), candidateErrors.sum(), candidatesFound.sum(), queued, busy);
        }
    }

    @Nullable
    public BlockPos poll(String moduleId) {
        PositionQueue queue = queues.get(moduleId);
        return queue == null ? null : queue.poll();
    }

    public void clear(String moduleId) {
        PositionQueue queue = queues.get(moduleId);
        if (queue != null) queue.clear();
    }

    // 工作池仍忙时返回 false，本轮不排队
    public boolean submit(List<SearchSpec> specs, int threads) {
        if (specs == null || specs.isEmpty()) return false;

        // Never merge a fresh scan into an unconsumed round. Otherwise an old
        // queue can occupy all 10k slots and reject newly discovered higher-priority
        // candidates, breaking the construction phase ordering.
        for (SearchSpec spec : specs) {
            PositionQueue queue = queues.get(spec.moduleId());
            if (queue != null && !queue.isEmpty()) return false;
        }
        if (!busy.compareAndSet(false, true)) return false;

        if (CI_DIAGNOSTICS) {
            scanCounters.clear();
            for (SearchSpec spec : specs) scanCounters.put(spec.moduleId(), new ScanCounters());
        }

        List<Tile> tiles = new ArrayList<>();
        for (SearchSpec spec : specs) addTiles(spec, tiles);
        if (tiles.isEmpty()) {
            busy.set(false);
            return false;
        }

        int count = Math.max(1, threads);
        scheduler.execute(() -> runRound(tiles, count));
        return true;
    }

    private void runRound(List<Tile> tiles, int threads) {
        try {
            ensureWorkers(threads);
            Map<String, CandidateBatch> candidatesByModule = new HashMap<>();

            // Do not expose later-priority candidates while another tile could still
            // contain an earlier-priority candidate. Batches remain capped at 10k.
            for (int start = 0; start < tiles.size(); start += threads) {
                int end = Math.min(start + threads, tiles.size());
                List<Future<List<BlockPos>>> futures = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    Tile tile = tiles.get(i);
                    futures.add(workers.submit(() -> scan(tile)));
                }
                for (int i = start; i < end; i++) {
                    List<BlockPos> result;
                    try {
                        result = futures.get(i - start).get();
                    } catch (Throwable throwable) {
                        result = List.of();
                    }
                    SearchSpec spec = tiles.get(i).spec();
                    if (!result.isEmpty()) {
                        candidatesByModule
                                .computeIfAbsent(spec.moduleId(), ignored -> new CandidateBatch(spec.target()))
                                .addAll(result);
                    }
                }
            }

            for (Map.Entry<String, CandidateBatch> entry : candidatesByModule.entrySet()) {
                publish(entry.getKey(), entry.getValue().sorted());
            }
        } catch (Throwable throwable) {
            // 本轮中断，等待下一次提交
        } finally {
            busy.set(false);
        }
    }

    private void ensureWorkers(int count) {
        if (workers != null && workerCount == count) return;
        if (workers != null) workers.shutdown();
        workerCount = count;
        workers = Executors.newFixedThreadPool(count, daemon("Printer-Search-Worker"));
    }

    private void publish(String moduleId, List<ScheduledPosition> positions) {
        PositionQueue queue = queues.computeIfAbsent(moduleId, ignored -> new PositionQueue());
        for (ScheduledPosition candidate : positions) {
            queue.offer(candidate.pos(), candidate.priority());
        }
    }

    private static List<BlockPos> scan(Tile tile) {
        SearchSpec spec = tile.spec();
        ScanCounters counters = CI_DIAGNOSTICS
                ? INSTANCE.scanCounters.computeIfAbsent(spec.moduleId(), ignored -> new ScanCounters())
                : null;
        ScanTarget target = spec.target();
        @Nullable Vec3 eyePos = spec.eyePos();
        RadiusShapeType shape = spec.shape();
        double range = spec.range();

        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : tile.toBox()) {
            if (counters != null) counters.scanned.increment();
            if (eyePos != null && !PlayerUtils.canInteracted(pos, eyePos, range, shape)) {
                if (counters != null) counters.outOfRange.increment();
                continue;
            }

            boolean inWorkspace;
            try {
                inWorkspace = target.isInWorkspace(pos);
            } catch (Throwable throwable) {
                // 工作区判定失败时必须按“不可做”处理，否则会在选区之外挖掘/填充
                inWorkspace = false;
            }
            if (!inWorkspace) {
                if (counters != null) counters.outsideWorkspace.increment();
                continue;
            }

            boolean candidate;
            try {
                candidate = target.isCandidatePos(pos);
            } catch (Throwable throwable) {
                if (counters != null) counters.candidateErrors.increment();
                candidate = false;
            }
            if (candidate) {
                if (counters != null) counters.candidatesFound.increment();
                found.add(pos.immutable());
            } else if (counters != null) {
                counters.alreadyCorrect.increment();
            }
        }
        return found;
    }

    private static void addTiles(SearchSpec spec, List<Tile> out) {
        PrinterBox box = spec.box();
        int[] min = {box.minX, box.minY, box.minZ};
        int[] max = {box.maxX, box.maxY, box.maxZ};
        boolean[] inc = {box.xIncrement, box.yIncrement, box.zIncrement};

        IterationOrderType.Axis[] order = box.iterationMode.axis;
        int[] orderIdx = {axisIndex(order[0]), axisIndex(order[1]), axisIndex(order[2])};

        int[][] origins = new int[3][];
        for (int axis = 0; axis < 3; axis++) {
            origins[axis] = originSequence(min[axis], max[axis], inc[axis]);
        }

        // 轴顺序表示“先变化”的轴在前，因此最内层循环使用 order[0]，与 PrinterBox 的迭代方向一致
        for (int o2 : origins[orderIdx[2]]) {
            for (int o1 : origins[orderIdx[1]]) {
                for (int o0 : origins[orderIdx[0]]) {
                    int[] origin = new int[3];
                    origin[orderIdx[0]] = o0;
                    origin[orderIdx[1]] = o1;
                    origin[orderIdx[2]] = o2;

                    int[] tileMin = new int[3];
                    int[] tileMax = new int[3];
                    for (int axis = 0; axis < 3; axis++) {
                        if (inc[axis]) {
                            tileMin[axis] = origin[axis];
                            tileMax[axis] = Math.min(origin[axis] + TILE_EDGE - 1, max[axis]);
                        } else {
                            tileMax[axis] = origin[axis];
                            tileMin[axis] = Math.max(origin[axis] - TILE_EDGE + 1, min[axis]);
                        }
                    }
                    out.add(new Tile(spec,
                            tileMin[0], tileMin[1], tileMin[2],
                            tileMax[0], tileMax[1], tileMax[2]));
                }
            }
        }
    }

    private static int[] originSequence(int min, int max, boolean increment) {
        if (max < min) return new int[0];
        int count = (max - min) / TILE_EDGE + 1;
        int[] seq = new int[count];
        if (increment) {
            for (int i = 0; i < count; i++) seq[i] = min + i * TILE_EDGE;
        } else {
            for (int i = 0; i < count; i++) seq[i] = max - i * TILE_EDGE;
        }
        return seq;
    }

    private static int axisIndex(IterationOrderType.Axis axis) {
        return switch (axis) {
            case X -> 0;
            case Y -> 1;
            case Z -> 2;
        };
    }

    private static ThreadFactory daemon(String name) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private record Tile(
            SearchSpec spec,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ
    ) {
        PrinterBox toBox() {
            PrinterBox tileBox = new PrinterBox(minX, minY, minZ, maxX, maxY, maxZ);
            PrinterBox source = spec.box();
            tileBox.iterationMode = source.iterationMode;
            tileBox.xIncrement = source.xIncrement;
            tileBox.yIncrement = source.yIncrement;
            tileBox.zIncrement = source.zIncrement;
            return tileBox;
        }
    }

    private record ScheduledPosition(BlockPos pos, int priority, long sequence) {
    }

    private static final Comparator<ScheduledPosition> POSITION_ORDER =
            Comparator.comparingInt(ScheduledPosition::priority)
                    .thenComparingLong(ScheduledPosition::sequence);

    // Keeps only the 10k highest-priority candidates for one completed scan round.
    private static final class CandidateBatch {
        private static final int CAPACITY = 10_000;
        private final ScanTarget target;
        private final PriorityQueue<ScheduledPosition> best =
                new PriorityQueue<>(CAPACITY, POSITION_ORDER.reversed());
        private long sequence;

        CandidateBatch(ScanTarget target) {
            this.target = target;
        }

        void addAll(List<BlockPos> positions) {
            for (BlockPos pos : positions) {
                int priority;
                try {
                    priority = target.getCandidatePriority(pos);
                } catch (Throwable ignored) {
                    priority = 0;
                }
                ScheduledPosition candidate = new ScheduledPosition(pos.immutable(), priority, sequence++);
                if (best.size() < CAPACITY) {
                    best.add(candidate);
                } else if (POSITION_ORDER.compare(candidate, best.peek()) < 0) {
                    best.poll();
                    best.add(candidate);
                }
            }
        }

        List<ScheduledPosition> sorted() {
            List<ScheduledPosition> result = new ArrayList<>(best);
            result.sort(POSITION_ORDER);
            return result;
        }
    }

    // Bounded, coordinate-deduplicated, thread-safe priority queue.
    private static final class PositionQueue {
        private static final int CAPACITY = 10_000;

        private final PriorityBlockingQueue<ScheduledPosition> queue =
                new PriorityBlockingQueue<>(64, POSITION_ORDER);
        private final java.util.Set<BlockPos> present = ConcurrentHashMap.newKeySet();
        private final AtomicInteger size = new AtomicInteger();
        private final AtomicLong sequence = new AtomicLong();

        // Duplicate or over-capacity positions are rejected.
        boolean offer(BlockPos pos, int priority) {
            if (pos == null) return false;
            BlockPos immutable = pos.immutable();
            if (!present.add(immutable)) return false;
            if (size.get() >= CAPACITY) {
                present.remove(immutable);
                return false;
            }
            queue.add(new ScheduledPosition(immutable, priority, sequence.getAndIncrement()));
            size.incrementAndGet();
            return true;
        }

        @Nullable
        BlockPos poll() {
            ScheduledPosition candidate = queue.poll();
            if (candidate == null) return null;
            present.remove(candidate.pos());
            size.decrementAndGet();
            return candidate.pos();
        }

        boolean isEmpty() {
            return queue.isEmpty();
        }

        int size() {
            return size.get();
        }

        void clear() {
            queue.clear();
            present.clear();
            size.set(0);
        }
    }
}
