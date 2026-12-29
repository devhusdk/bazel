// Copyright 2014 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.devtools.build.lib.actions;

import static com.google.devtools.build.lib.profiler.AutoProfiler.profiled;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.flogger.GoogleLogger;
import com.google.devtools.build.lib.clock.BlazeClock;
import com.google.devtools.build.lib.concurrent.ThreadSafety.ThreadSafe;
import com.google.devtools.build.lib.profiler.AutoProfiler;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.ProfilerTask;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.worker.Worker;
import com.google.devtools.build.lib.worker.WorkerKey;
import com.google.devtools.build.lib.worker.WorkerPool;
import com.google.devtools.build.lib.worker.WorkerProcessStatus.Status;
import java.io.IOException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.NavigableSet;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/**
 * Used to keep track of resources consumed by the Blaze action execution threads and throttle them
 * when necessary.
 *
 * <p>Threads which are known to consume a significant amount of resources should call {@link
 * #acquireResources} method. This method will check whether requested resources are available and
 * will either mark them as used and allow the thread to proceed or will block the thread until
 * requested resources will become available. When the thread completes its task, it must release
 * allocated resources by calling {@link #releaseResources} method.
 *
 * <p>Available resources can be calculated using one of three ways:
 *
 * <ol>
 *   <li>They can be preset using {@link #setAvailableResources(ResourceSet)} method. This is used
 *       mainly by the unit tests (however it is possible to provide a future option that would
 *       artificially limit amount of CPU/RAM consumed by the Blaze).
 *   <li>They can be preset based on the /proc/cpuinfo and /proc/meminfo information. Blaze will
 *       calculate amount of available CPU cores (adjusting for hyperthreading logical cores) and
 *       amount of the total available memory and will limit itself to the number of effective cores
 *       and 2/3 of the available memory. For details, please look at the {@link
 *       LocalHostCapacity#getLocalHostCapacity} method.
 * </ol>
 *
 * <p>The resource manager also allows a slight overallocation of the resources to account for the
 * fact that requested resources are usually estimated using a pessimistic approximation. When
 * {@code --allow_one_action_on_resource_unavailable} is enabled, an unused resource type can be
 * acquired even if the request exceeds its capacity. Worker quota and concurrency limits can still
 * block acquisition.
 */
@ThreadSafe
public class ResourceManager implements ResourceEstimator {

  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  private boolean allowOneActionOnResourceUnavailable;

  private boolean preventLocalStarvation;

  /**
   * A handle returned by {@link #acquireResources(ActionExecutionMetadata, ResourceSet,
   * ResourcePriority)} that must be closed in order to free the resources again.
   */
  public static class ResourceHandle implements AutoCloseable {
    private final ResourceManager manager;
    private Worker worker;
    private final ResourceRequest request;
    private final long resourceAcquiredTime;

    private ResourceHandle(ResourceManager manager, ResourceRequest request, Worker worker) {
      this.manager = manager;
      this.resourceAcquiredTime = BlazeClock.instance().nanoTime();
      this.worker = worker;
      this.request = request;
    }

    @Nullable
    public Worker getWorker() {
      return worker;
    }

    @VisibleForTesting
    ResourceRequest getRequest() {
      return request;
    }

    /** Closing the ResourceHandle releases the resources associated with it. */
    @Override
    public void close() throws IOException, InterruptedException {
      manager.releaseResources(request, worker);
      Profiler.instance()
          .completeTask(
              resourceAcquiredTime, ProfilerTask.LOCAL_ACTION_COUNTS, "Resources acquired");
    }

    public void invalidateAndClose(@Nullable Exception e) throws IOException, InterruptedException {
      // If there is an exception, we need to set the kill cause before invalidating the object.
      // This ensures that the worker implementation updates their worker metrics accordingly
      // if/when it destroys itself.
      if (e != null) {
        if (e instanceof InterruptedException) {
          worker.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_INTERRUPTED_EXCEPTION);
        } else if (e instanceof IOException) {
          worker.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_IO_EXCEPTION);
        } else if (e instanceof UserExecException userExecException) {
          if (userExecException.getFailureDetail().hasWorker()) {
            worker
                .getStatus()
                .maybeUpdateStatus(
                    Status.PENDING_KILL_DUE_TO_USER_EXEC_EXCEPTION,
                    userExecException.getFailureDetail().getWorker().getCode());
          }
        } else {
          worker.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_USER_EXEC_EXCEPTION);
        }
      } else {
        worker.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_UNKNOWN);
      }

      manager.workerPool.invalidateWorker(worker);
      worker = null;
      this.close();
    }

    /**
     * Destroys the worker, whose sandbox couldn't be prepared because of {@code e}, and returns a
     * new worker that takes its place. The handle keeps its resources.
     */
    public Worker replaceWorker(IOException e) throws IOException, InterruptedException {
      // Multiplex workers share the status of their process, which keeps running for the others.
      if (!worker.getWorkerKey().isMultiplex()) {
        worker.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_IO_EXCEPTION);
      }
      logger.atInfo().withCause(e).log(
          "Replacing %s worker (id %d), whose sandbox couldn't be prepared",
          worker.getWorkerKey().getMnemonic(), worker.getWorkerId());
      worker = manager.workerPool.replaceWorker(worker);
      return worker;
    }
  }

  private final ThreadLocal<Boolean> threadLocked =
      new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
          return false;
        }
      };

  /**
   * Defines the possible priorities of resources. The earlier elements in this enum will get first
   * chance at grabbing resources.
   */
  public enum ResourcePriority {
    LOCAL(), // Local execution not under dynamic execution
    DYNAMIC_WORKER(),
    DYNAMIC_STANDALONE();
  }

  public ResourceManager() {
    this.allowOneActionOnResourceUnavailable = false;
  }

  public void setAllowOneActionOnResourceUnavailable(boolean allowOneActionOnResourceUnavailable) {
    this.allowOneActionOnResourceUnavailable = allowOneActionOnResourceUnavailable;
  }

  /**
   * Sets whether the oldest local request that is missing a resource is only passed by younger ones
   * that don't make it wait longer for that resource.
   *
   * <p>Otherwise, every request that fits is granted, so one that needs much of a resource can wait
   * for as long as others keep taking the little that becomes free.
   */
  public synchronized void setPreventLocalStarvation(boolean preventLocalStarvation) {
    this.preventLocalStarvation = preventLocalStarvation;
  }

  /** Returns prediction of RAM in Mb used by registered actions. */
  @Override
  public double getUsedMemoryInMb() {
    return usedResources.getOrDefault(ResourceSet.MEMORY, 0d);
  }

  /** Returns prediction of CPUs used by registered actions. */
  @Override
  public double getUsedCPU() {
    return usedResources.getOrDefault(ResourceSet.CPU, 0d);
  }

  // Allocated resources are allowed to go "negative", but at least
  // MIN_NECESSARY_RATIO portion of each resource should be available.
  // Please note that this value is purely empirical - we assume that generally
  // requested resources are somewhat pessimistic and thread would end up
  // using less than requested amount.
  private static final Double DEFAULT_MIN_NECESSARY_RATIO = 1.0;
  private static final ImmutableMap<String, Double> MIN_NECESSARY_RATIO =
      ImmutableMap.of(ResourceSet.CPU, 0.6);
  private static final int MAX_ACTIONS_PER_CPU = 3;

  // The key of the local test slots in a map of reservations. The other keys are worker keys and
  // the names of resources.
  private static final Object LOCAL_TEST_COUNT = new Object();

  // The key, in a map of reservations, of how much of a resource the oldest request that is missing
  // it needs to start, see reserveMissing().
  private record NeededByOldest(String resource) {}

  // More than the rounding errors in sums of resource amounts, less than anyone cares about.
  private static final double ROUNDING_TOLERANCE = 0.0001;

  // What a request collects first if it needs nothing.
  private static final Object NOTHING = new Object();

  // The order in which waiting requests collect their resources, see reserveFor(). Any order
  // prevents starvation, as long as it is the same for all requests.
  private static final Comparator<String> COLLECTION_ORDER =
      Comparator.comparing((String name) -> name.equals(ResourceSet.CPU))
          .thenComparing(name -> name.equals(ResourceSet.MEMORY))
          .thenComparing(Comparator.naturalOrder());

  // Pair of requested resources and latch represented it for waiting.
  record WaitingRequest(
      long turn, ResourceRequest getResourceRequest, ResourceLatch getResourceLatch) {}

  /**
   * The requests of blocked threads, in the order in which they get their turn.
   *
   * <p>They are grouped by the resource that they collect first. Once nothing is left of it, no
   * further request of the group can be granted or reserve anything, so a pass over the queue skips
   * the rest of the group. Requests that are missing only a later resource are still visited, for
   * example all waiting tests if the number of test slots isn't limited.
   */
  private final class WaitingRequests {
    private final boolean newestFirst;
    private final Map<Object, NavigableSet<WaitingRequest>> groups = new HashMap<>();
    private long added = 0;

    WaitingRequests(boolean newestFirst) {
      this.newestFirst = newestFirst;
    }

    void add(ResourceRequest request, ResourceLatch latch) {
      added++;
      groups
          .computeIfAbsent(
              firstCollected(request.getResourceSet()),
              unused -> new TreeSet<>(Comparator.comparingLong(WaitingRequest::turn)))
          .add(new WaitingRequest(newestFirst ? -added : added, request, latch));
    }

    void remove(ResourceRequest request) {
      Object resource = firstCollected(request.getResourceSet());
      NavigableSet<WaitingRequest> group = groups.get(resource);
      if (group != null
          && group.removeIf(waiting -> waiting.getResourceRequest() == request)
          && group.isEmpty()) {
        groups.remove(resource);
      }
    }

    /** Visits the requests in order, except those whose group {@code isExhausted}. */
    void process(Visitor visitor, Predicate<Object> isExhausted) throws InterruptedException {
      PriorityQueue<Cursor> cursors = new PriorityQueue<>(Comparator.comparingLong(Cursor::turn));
      groups.forEach((resource, group) -> cursors.add(new Cursor(resource, group.iterator())));
      try {
        while (!cursors.isEmpty()) {
          Cursor cursor = cursors.poll();
          if (visitor.visit(cursor.next)) {
            cursor.remaining.remove();
          } else if (isExhausted.test(cursor.resource)) {
            continue;
          }
          if (cursor.advance()) {
            cursors.add(cursor);
          }
        }
      } finally {
        groups.values().removeIf(Set::isEmpty);
      }
    }

    void clear() {
      for (Set<WaitingRequest> group : groups.values()) {
        for (WaitingRequest waiting : group) {
          waiting.getResourceLatch().getLatch().countDown();
        }
      }
      groups.clear();
    }

    boolean isEmpty() {
      return groups.isEmpty();
    }

    int size() {
      return groups.values().stream().mapToInt(Set::size).sum();
    }

    interface Visitor {
      /** Returns whether the request no longer has to wait. */
      boolean visit(WaitingRequest waiting) throws InterruptedException;
    }

    /** The position of a pass in a group, which is never empty. */
    private static final class Cursor {
      private final Object resource;
      private final Iterator<WaitingRequest> remaining;
      private WaitingRequest next;

      Cursor(Object resource, Iterator<WaitingRequest> remaining) {
        this.resource = resource;
        this.remaining = remaining;
        this.next = remaining.next();
      }

      long turn() {
        return next.turn();
      }

      boolean advance() {
        if (!remaining.hasNext()) {
          return false;
        }
        next = remaining.next();
        return true;
      }
    }
  }

  private final WaitingRequests localRequests = new WaitingRequests(/* newestFirst= */ false);

  // The local requests of tests. They only get what those in localRequests leave: other actions can
  // be waiting for the outputs of a build action, but hardly ever for a test. A test still gets its
  // turn: a build has a finite number of build actions, and none waits for a test to get resources.
  private final WaitingRequests localTestRequests = new WaitingRequests(/* newestFirst= */ false);

  // Dynamic requests should be LIFO, because we are more likely to win the race on newer actions.
  private final WaitingRequests dynamicWorkerRequests =
      new WaitingRequests(/* newestFirst= */ true);

  private final WaitingRequests dynamicStandaloneRequests =
      new WaitingRequests(/* newestFirst= */ true);

  private WorkerPool workerPool;

  // The total amount of available for Bazel resources on the local host. Must be set by
  // an explicit call to setAvailableResources(), often using
  // LocalHostCapacity.getLocalHostCapacity() as an argument.
  @VisibleForTesting public ResourceSet availableResources = null;

  // Used amount of resources. Corresponds to the resource
  // definition in the ResourceSet class.
  private Map<String, Double> usedResources = new HashMap<>();

  // What each running action was granted, by the id of its request.
  private final Map<Integer, ResourceSet> grantedResources = new HashMap<>();

  // Used local test count. Corresponds to the local test count definition in the ResourceSet class.
  private int usedLocalTestCount;

  // The following flags are responsible for experimental action scheduling based on load of the
  // machine.
  //
  // With this functionality the whole timeline is splitted on the window of the same duration.
  // In this case the CPU usage by blaze is defined by the formula:
  // CPU usage = System CPU load + Window estimation.
  // System CPU load defined by information about system running blaze process.
  // Window estimation is an sum of ResourceSets defined for all action started to run during this
  // window. This term added to compensate the pressure by actions which are started to run during
  // the window but not represented on CPU load yet.

  // Experimental scheduling have showed the large benefit on a large local builds on a powerful
  // machines with the large number of cores.
  // The known issue with this flag that it cannot distinguish the load of Bazel and load of
  // different process on the machine, so it tries to load machine no more than defined in flag
  // local_resources, so for better utilization it's recommended to set
  // --local_resources=cpu=HOST_CPUS.

  // Enables experimental action scheduling using CPU load of a machine.
  private boolean cpuLoadScheduling;
  // Enables experimental action scheduling using memory load of a machine.
  private boolean memoryLoadScheduling;
  // The size of window for running actions.
  private Duration windowSize = Duration.ofSeconds(5);
  // Estimation of CPU usage by actions started during the window.
  private double windowEstimationCpu;
  // Estimation of memory usage by actions started during the window.
  private double windowEstimationMemory;
  // Set of request ids which resource acquiring started during the window.
  private final Set<Integer> windowRequestIds = new HashSet<>();
  // Executor for periodic window update.
  ScheduledExecutorService windowUpdateExecutor = Executors.newScheduledThreadPool(1);
  // Future for periodic window update.
  ScheduledFuture<?> windowUpdateFuture = null;
  // Total number of actions running locally.
  private int runningActions = 0;
  // Collects the information about the load of a machine.
  private MachineLoadProvider machineLoadProvider;

  public void initializeLoadFunctionality(
      MachineLoadProvider machineLoadProvider,
      boolean cpuLoadScheduling,
      boolean memoryLoadScheduling,
      Duration windowSize) {
    this.machineLoadProvider = machineLoadProvider;
    this.cpuLoadScheduling = cpuLoadScheduling;
    this.memoryLoadScheduling = memoryLoadScheduling;
    this.windowSize = windowSize;
  }

  class WindowUpdateRunner extends Thread {
    public WindowUpdateRunner(String name) {
      super(name);
    }

    @Override
    public void run() {
      try {
        windowUpdate();
      } catch (IOException | InterruptedException e) {
        logger.atWarning().withCause(e).log(
            "Exception while updating window of locally scheduled action: %s", e);
      }
    }
  }

  synchronized void windowUpdate() throws IOException, InterruptedException {
    windowRequestIds.clear();
    windowEstimationCpu = 0.0;
    windowEstimationMemory = 0.0;
    processAllWaitingRequests();
  }

  /**
   * Resets resource manager state and releases all thread locks.
   *
   * <p>Note - it does not reset available resources. Use separate call to setAvailableResources().
   */
  public synchronized void resetResourceUsage() {
    usedResources = new HashMap<>();
    grantedResources.clear();
    usedLocalTestCount = 0;
    localRequests.clear();
    localTestRequests.clear();
    dynamicWorkerRequests.clear();
    dynamicStandaloneRequests.clear();

    windowRequestIds.clear();
    windowEstimationCpu = 0.0;
    windowEstimationMemory = 0.0;
    runningActions = 0;
  }

  /**
   * Sets available resources using given resource set.
   *
   * <p>Must be called at least once before using resource manager.
   */
  public synchronized void setAvailableResources(ResourceSet resources) {
    Preconditions.checkNotNull(resources);
    resetResourceUsage();
    availableResources = resources;
    logger.atInfo().log("Set available resources: %s", resources);
  }

  public synchronized void scheduleLoadWindowUpdate() {
    if (windowUpdateFuture != null) {
      windowUpdateFuture.cancel(true);
    }

    if (cpuLoadScheduling || memoryLoadScheduling) {
      windowUpdateFuture =
          windowUpdateExecutor.scheduleAtFixedRate(
              new WindowUpdateRunner("window-update"), 0, windowSize.toMillis(), MILLISECONDS);
    }
  }

  /** Sets worker pool for taking the workers. Must be called before requesting the workers. */
  public void setWorkerPool(WorkerPool workerPool) {
    this.workerPool = workerPool;
  }

  /** Generates the ids for requests */
  private static final AtomicInteger requestIdGenerator = new AtomicInteger(0);

  /** Request with the information of resource acquiring. */
  record ResourceRequest(
      ActionExecutionMetadata getOwner,
      ResourceSet getResourceSet,
      ResourcePriority getPriority,
      int getId) {}
  ;

  /**
   * Acquires requested resource set. Permanently insufficient requests fail on initial acquisition
   * when {@code --allow_one_action_on_resource_unavailable} is disabled; otherwise, this method
   * will block if the resource is not available. NB! This method must be thread-safe!
   */
  public ResourceHandle acquireResources(
      ActionExecutionMetadata owner, ResourceSet resources, ResourcePriority priority)
      throws InterruptedException, IOException, ExecException {
    Preconditions.checkNotNull(
        resources, "acquireResources called with resources == NULL during %s", owner);
    Preconditions.checkState(
        !threadHasResources(), "acquireResources with existing resource lock during %s", owner);

    ResourceLatch resourceLatch = null;

    // Validate requested resources exist before creating a request.
    assertResourcesTracked(resources);
    ResourceRequest request =
        new ResourceRequest(owner, resources, priority, requestIdGenerator.getAndIncrement());

    AutoProfiler p =
        profiled("Acquiring resources for: " + owner.describe(), ProfilerTask.ACTION_LOCK);
    try {
      resourceLatch = acquire(request);
      if (resourceLatch.getLatch() != null) {
        resourceLatch.getLatch().await();
      }
    } catch (InterruptedException e) {
      // Synchronize on this to avoid any racing with #processWaitingRequests
      synchronized (this) {
        if (resourceLatch != null) {
          if (resourceLatch.getLatch() == null || resourceLatch.getLatch().getCount() == 0) {
            // Resources already acquired by other side. Release them, but not inside this
            // synchronized block to avoid deadlock. A request that failed has none.
            if (resourceLatch.getFailure() == null) {
              release(request, resourceLatch.getWorker());
            }
          } else {
            // Inform other side that resources shouldn't be acquired.
            resourceLatch.getLatch().countDown();
            queueOf(request).remove(request);
            if (preventLocalStarvation) {
              // Others may be waiting only for what was reserved for this request.
              processAllWaitingRequests();
            }
          }
        }
      }
      throw e;
    }

    CountDownLatch latch;
    Worker worker;
    synchronized (this) {
      if (resourceLatch.getFailure() != null) {
        throw resourceLatch.getFailure();
      }
      latch = resourceLatch.getLatch();
      worker = resourceLatch.getWorker();
    }
    threadLocked.set(true);

    // Profile acquisition only if it waited for resource to become available.
    if (latch != null) {
      p.complete();
    }

    return new ResourceHandle(this, request, worker);
  }

  @Nullable
  @VisibleForTesting
  synchronized Worker incrementResources(ResourceRequest request)
      throws IOException, InterruptedException {
    ResourceSet resources = request.getResourceSet();
    // Must come first: if the worker fails to start, nobody releases what was marked as used.
    Worker worker =
        resources.getWorkerKey() == null
            ? null
            : workerPool.borrowWorker(resources.getWorkerKey());

    resources
        .getResources()
        .forEach(
            (key, value) -> {
              if (usedResources.containsKey(key)) {
                value += usedResources.get(key);
              }
              usedResources.put(key, value);
            });
    grantedResources.put(request.getId(), resources);

    windowRequestIds.add(request.getId());
    windowEstimationCpu += resources.getResources().getOrDefault(ResourceSet.CPU, 0.0);
    windowEstimationMemory += resources.getResources().getOrDefault(ResourceSet.MEMORY, 0.0);
    usedLocalTestCount += resources.getLocalTestCount();
    if (worker == null) {
      runningActions++;
    }
    return worker;
  }

  /** Return true if any resources have been claimed through this manager. */
  public synchronized boolean inUse() {
    return !usedResources.isEmpty()
        || usedLocalTestCount != 0
        || !localRequests.isEmpty()
        || !localTestRequests.isEmpty()
        || !dynamicWorkerRequests.isEmpty()
        || !dynamicStandaloneRequests.isEmpty();
  }

  /** Return true iff this thread has a lock on non-zero resources. */
  public boolean threadHasResources() {
    return threadLocked.get();
  }

  /**
   * Releases previously requested resource.
   *
   * <p>NB! This method must be thread-safe!
   *
   * @param request initial request of resource acquiring
   * @param worker the worker, which used during execution
   * @throws java.io.IOException if could not return worker to the workerPool
   */
  void releaseResources(ResourceRequest request, @Nullable Worker worker)
      throws IOException, InterruptedException {
    Preconditions.checkNotNull(
        request.getResourceSet(),
        "releaseResources called with resources == NULL during %s",
        request.getOwner());

    Preconditions.checkState(
        threadHasResources(),
        "releaseResources without resource lock during %s",
        request.getOwner());

    try {
      release(request, worker);
    } finally {
      threadLocked.set(false);
    }
  }

  public void releaseResourceOwnership() {
    threadLocked.set(false);
  }

  public void acquireResourceOwnership() {
    threadLocked.set(true);
  }

  /**
   * Returns the pair of worker and latch. Worker should be null if there is no workerKey in
   * resources. The latch isn't null if we could not acquire the resources right now and need to
   * wait.
   */
  @VisibleForTesting
  synchronized ResourceLatch acquire(ResourceRequest request)
      throws IOException, InterruptedException, UserExecException {
    ResourceSet resources = request.getResourceSet();
    // Permanent limits must be checked before enqueueing; waiting latches cannot deliver an error.
    if (!allowOneActionOnResourceUnavailable) {
      checkResourceAvailable(
          availableResources.getLocalTestCount(),
          resources.getLocalTestCount(),
          "local_test_count");
      for (Map.Entry<String, Double> resource : resources.getResources().entrySet()) {
        String key = resource.getKey();
        double requested =
            resource.getValue()
                * MIN_NECESSARY_RATIO.getOrDefault(key, DEFAULT_MIN_NECESSARY_RATIO);
        checkResourceAvailable(availableResources.get(key), requested, key);
      }
    }
    Map<Object, Double> reserved = new HashMap<>();
    if (preventLocalStarvation) {
      reserveForAll(localRequests, reserved);
      if (request.getPriority() != ResourcePriority.LOCAL || isDeferredTest(request)) {
        reserveForAll(localTestRequests, reserved);
      }
    }
    if (areResourcesAvailable(resources, reserved)) {
      Worker worker = incrementResources(request);
      return new ResourceLatch(/* latch= */ null, worker);
    }
    ResourceLatch latch = new ResourceLatch(new CountDownLatch(1), /* worker= */ null);
    queueOf(request).add(request, latch);
    return latch;
  }

  private WaitingRequests queueOf(ResourceRequest request) {
    return switch (request.getPriority()) {
      case LOCAL -> isDeferredTest(request) ? localTestRequests : localRequests;
      case DYNAMIC_WORKER -> dynamicWorkerRequests;
      case DYNAMIC_STANDALONE -> dynamicStandaloneRequests;
    };
  }

  /** Returns whether the request has to let the waiting requests of build actions go first. */
  private static boolean isDeferredTest(ResourceRequest request) {
    // Only the spawn that runs the test itself takes a test slot. Those that process its results
    // don't, so they can finish what has started.
    return request.getPriority() == ResourcePriority.LOCAL
        && request.getResourceSet().getLocalTestCount() > 0;
  }

  /** Release resources and process the queues of waiting threads. */
  private synchronized void release(ResourceRequest request, @Nullable Worker worker)
      throws IOException, InterruptedException {
    if (worker != null) {
      this.workerPool.returnWorker(worker.getWorkerKey(), worker);
    }

    ResourceSet resources = request.getResourceSet();
    grantedResources.remove(request.getId());
    usedLocalTestCount -= resources.getLocalTestCount();
    // TODO(bazel-team): (2010) rounding error can accumulate and value below can end up being
    // e.g. 1E-15. So if it is small enough, we set it to 0. But maybe there is a better solution.
    Set<String> toRemove = new HashSet<>();
    for (Map.Entry<String, Double> resource : resources.getResources().entrySet()) {
      String key = resource.getKey();
      double value = usedResources.getOrDefault(key, 0.0) - resource.getValue();
      usedResources.put(key, value);
      if (value < ROUNDING_TOLERANCE) {
        toRemove.add(key);
      }
    }
    usedResources.keySet().removeAll(toRemove);
    for (String key : toRemove) {
      usedResources.remove(key);
    }

    if (windowRequestIds.remove(request.getId())) {
      windowEstimationCpu -= resources.getResources().getOrDefault(ResourceSet.CPU, 0.0);
      windowEstimationMemory -= resources.getResources().getOrDefault(ResourceSet.MEMORY, 0.0);
    }
    runningActions--;

    processAllWaitingRequests();
  }

  private synchronized void processAllWaitingRequests() throws InterruptedException {
    Map<Object, Double> reserved = new HashMap<>();
    processWaitingRequests(localRequests, reserved);
    processWaitingRequests(localTestRequests, reserved);
    processWaitingRequests(dynamicWorkerRequests, reserved);
    processWaitingRequests(dynamicStandaloneRequests, reserved);
  }

  private synchronized void processWaitingRequests(
      WaitingRequests requests, Map<Object, Double> reserved) throws InterruptedException {
    if (requests.isEmpty()) {
      return;
    }

    requests.process(
        waiting -> {
          ResourceRequest request = waiting.getResourceRequest();
          if (!areResourcesAvailable(request.getResourceSet(), reserved)) {
            if (preventLocalStarvation) {
              reserveFor(request, reserved);
            }
            return false;
          }
          try {
            waiting.getResourceLatch().setWorker(incrementResources(request));
          } catch (IOException e) {
            // Only this request failed, not the action on whose thread the queue is processed.
            waiting.getResourceLatch().setFailure(e);
          }
          waiting.getResourceLatch().getLatch().countDown();
          return true;
        },
        resource -> isExhausted(resource, reserved));
  }

  private synchronized void reserveForAll(WaitingRequests requests, Map<Object, Double> reserved)
      throws InterruptedException {
    if (requests.isEmpty()) {
      return;
    }

    requests.process(
        waiting -> {
          reserveFor(waiting.getResourceRequest(), reserved);
          return false;
        },
        resource -> isExhausted(resource, reserved));
  }

  /**
   * Returns whether nothing is left of the {@link #firstCollected} resource of a request. During a
   * pass over the waiting requests, that doesn't change anymore: resources only become free before
   * it, and what is reserved stays reserved.
   *
   * <p>Then no other request that collects this resource first can be granted. It can't change what
   * is reserved either: it gets no further than this resource, of which everything is reserved
   * already. As long as {@link #reserveMissing} leaves some room, less than everything is reserved,
   * so nothing is skipped.
   */
  @VisibleForTesting
  synchronized boolean isExhausted(Object resource, Map<Object, Double> reserved) {
    if (resource instanceof WorkerKey workerKey) {
      return !isWorkerAvailable(workerKey, reserved);
    }
    Double amount = reserved.get(resource);
    return amount != null && amount == Double.POSITIVE_INFINITY;
  }

  /**
   * Adds to {@code reserved} what requests behind {@code request} have to leave to it.
   *
   * <p>A request collects its resources in a fixed order: worker, test slots, extra resources,
   * memory, CPUs. It keeps the amounts that it can already get. Of the first resource that it can't
   * get, younger requests only get what doesn't make it wait longer, see {@link #reserveMissing}.
   * What comes later in the order is left to others, as {@code request} couldn't use it yet. It
   * keeps nothing while it has to wait for an older one, see {@link #hasToWaitForOldest}. This way,
   *
   * <ul>
   *   <li>each request gets its turn, at the latest when it is the oldest one: nobody takes what it
   *       keeps, and enough of what it is missing becomes free once the running actions end;
   *   <li>CPUs, which nearly every action needs, are only idle for a request that has everything
   *       else.
   * </ul>
   *
   * <p>Nothing is reserved for dynamic requests, as the newest of them go first on purpose.
   */
  private synchronized void reserveFor(ResourceRequest request, Map<Object, Double> reserved) {
    if (request.getPriority() != ResourcePriority.LOCAL) {
      return;
    }

    ResourceSet resources = request.getResourceSet();
    if (hasToWaitForOldest(resources, reserved)) {
      return;
    }
    Map<Object, Double> kept = new HashMap<>();
    if (collect(resources, reserved, kept)) {
      kept.forEach((resource, amount) -> reserved.merge(resource, amount, Double::sum));
    }
  }

  /** Returns the key of the resource with which {@link #collect} starts. */
  @VisibleForTesting
  Object firstCollected(ResourceSet resources) {
    if (resources.getWorkerKey() != null) {
      return resources.getWorkerKey();
    }
    if (resources.getLocalTestCount() > 0) {
      return LOCAL_TEST_COUNT;
    }
    return resources.getResources().entrySet().stream()
        .filter(resource -> resource.getValue() != 0)
        .map(Map.Entry::getKey)
        .min(COLLECTION_ORDER)
        .<Object>map(name -> name)
        .orElse(NOTHING);
  }

  /**
   * Sets {@code kept} to what has to be reserved for {@code resources}. Returns false if nothing
   * should be, because neither a running action nor an older request is in the way.
   */
  private synchronized boolean collect(
      ResourceSet resources, Map<Object, Double> reserved, Map<Object, Double> kept) {
    WorkerKey workerKey = resources.getWorkerKey();
    if (workerKey != null) {
      if (!isWorkerAvailable(workerKey, reserved)) {
        kept.put(workerKey, Double.POSITIVE_INFINITY);
        return true;
      }
      kept.put(workerKey, 1.0);
    }

    int localTestCount = resources.getLocalTestCount();
    if (localTestCount > 0) {
      if (!isLocalTestCountAvailable(localTestCount, reserved)) {
        kept.put(LOCAL_TEST_COUNT, Double.POSITIVE_INFINITY);
        return true;
      }
      kept.put(LOCAL_TEST_COUNT, (double) localTestCount);
    }

    for (Map.Entry<String, Double> resource :
        ImmutableList.sortedCopyOf(
            Map.Entry.comparingByKey(COLLECTION_ORDER), resources.getResources().entrySet())) {
      String key = resource.getKey();
      if (resource.getValue() == 0) {
        continue;
      }
      if (!isResourceAvailable(resource, reserved)) {
        reserveMissing(resource, reserved, kept);
        // With scheduling by load, the load of other processes can be in the way. That doesn't end
        // by holding back actions, and if nothing else runs, the build would stand still.
        return usedResources.getOrDefault(key, 0.0) > 0 || reserved.containsKey(key);
      }
      kept.put(key, resource.getValue());
    }
    return true;
  }

  /**
   * Adds to {@code kept} what has to be reserved of a resource that a request can't get yet: all
   * that is left, except for what others can use without making the request wait longer for it.
   *
   * <p>The request starts once no more is in use than what fits next to it. Running actions that
   * need more than that have to end first in any case. The others may still run then. As long as
   * they and those that start now fit next to the request together, it doesn't have to wait for any
   * of them. If it needs more than there is to start, there is no room, so nobody passes it.
   *
   * <p>Only the oldest request that is missing the resource determines that room. A younger one
   * that would fit there, but finds too little left, gets the rest reserved, so smaller ones don't
   * pass it. For one that needs more than the room, see {@link #hasToWaitForOldest}.
   *
   * <p>Rounding must not make the oldest request wait for one that passed it, so {@link
   * #isAvailable} lets it start if no more than {@link #ROUNDING_TOLERANCE} is missing.
   */
  private synchronized void reserveMissing(
      Map.Entry<String, Double> resource, Map<Object, Double> reserved, Map<Object, Double> kept) {
    String key = resource.getKey();
    // With scheduling by load, it isn't known how much of the measured load ends with which action.
    if (isScheduledByLoad(key) || reserved.containsKey(new NeededByOldest(key))) {
      kept.put(key, Double.POSITIVE_INFINITY);
      return;
    }

    double needed = getNeededAmount(resource, reserved);
    double unreserved = availableResources.get(key) - reserved.getOrDefault(key, 0.0);
    double roomLeft = unreserved - needed;
    for (ResourceSet granted : grantedResources.values()) {
      double amount = granted.getResources().getOrDefault(key, 0.0);
      if (fitTogether(key, amount, needed)) {
        roomLeft -= amount;
      }
    }
    double left = unreserved - usedResources.getOrDefault(key, 0.0);
    // Without any room, nobody can get anything. Infinity shows that to isExhausted().
    kept.put(
        key,
        roomLeft < ROUNDING_TOLERANCE
            ? Double.POSITIVE_INFINITY
            : Math.max(0, left - roomLeft));
    kept.put(new NeededByOldest(key), needed);
  }

  /**
   * Returns whether a request can't start before an older one, because it needs more of a resource
   * that the older one is missing than what fits next to that one, see {@link #reserveMissing}.
   *
   * <p>Nothing is reserved for it then. Otherwise, several such requests could keep all the memory
   * while they wait for CPUs, and nobody could use the room next to the oldest one. They still get
   * their turn: the oldest of all waiting requests never has to wait for an older one.
   */
  private synchronized boolean hasToWaitForOldest(
      ResourceSet resources, Map<Object, Double> reserved) {
    for (Map.Entry<String, Double> resource : resources.getResources().entrySet()) {
      String key = resource.getKey();
      Double neededByOldest = reserved.get(new NeededByOldest(key));
      // An amount of 0 always fits, even next to a request for more than there is.
      if (resource.getValue() > 0
          && neededByOldest != null
          && !fitTogether(key, resource.getValue(), neededByOldest)) {
        return true;
      }
    }
    return false;
  }

  private synchronized boolean fitTogether(String resource, double amount, double other) {
    return amount + other <= availableResources.get(resource) + ROUNDING_TOLERANCE;
  }

  private boolean isScheduledByLoad(String resource) {
    return switch (resource) {
      case ResourceSet.CPU -> cpuLoadScheduling;
      case ResourceSet.MEMORY -> memoryLoadScheduling;
      default -> false;
    };
  }

  /** Throws an exception if requested extra resource isn't being tracked */
  private void assertResourcesTracked(ResourceSet resources) throws ExecException {
    for (Map.Entry<String, Double> resource : resources.getResources().entrySet()) {
      String key = resource.getKey();
      if (!availableResources.getResources().containsKey(key)) {
        StringBuilder message = new StringBuilder();
        message.append("Resource ");
        message.append(key);
        message.append(" is not being tracked by the resource manager.");
        message.append(" Available resources are: ");
        message.append(String.join(", ", availableResources.getResources().keySet()));
        throw new UserExecException(
            FailureDetails.FailureDetail.newBuilder()
                .setMessage(message.toString())
                .setLocalExecution(
                    FailureDetails.LocalExecution.newBuilder()
                        .setCode(FailureDetails.LocalExecution.Code.UNTRACKED_RESOURCE)
                        .build())
                .build());
      }
    }
  }

  private static <T extends Number> void checkResourceAvailable(
      T available, T requested, String resourceName) throws UserExecException {
    if (available.doubleValue() < requested.doubleValue()) {
      throw new UserExecException(
          FailureDetails.FailureDetail.newBuilder()
              .setMessage(
                  String.format(
                      "The `%s` resources are not enough to fulfill the request. To allow Bazel to"
                          + " bypass this limitation, please adjust the --local_resources flag or"
                          + " specify --allow_one_action_on_resource_unavailable in your Bazel"
                          + " command.",
                      resourceName))
              .setLocalExecution(
                  FailureDetails.LocalExecution.newBuilder()
                      .setCode(FailureDetails.LocalExecution.Code.NOT_ENOUGH_LOCAL_RESOURCE)
                      .build())
              .build());
    }
  }

  private boolean isAvailable(
      double available, double trackedUsage, double effectiveUsage, double requested) {
    // Resources are considered available if any one of the conditions below is true:
    // 1) If resource is not requested at all, it is available.
    // 2) If resource is not tracked as used at the moment and the flag
    // "allow_one_action_on_resource_unavailable" is enabled, it is considered to be
    // available regardless of how much is requested.
    // 3) If effective resource usage and the requested amount fit within the available amount. With
    // reservations, rounding must not decide that, see reserveMissing().
    return requested == 0
        || (allowOneActionOnResourceUnavailable && trackedUsage == 0)
        || effectiveUsage + requested
            <= available + (preventLocalStarvation ? ROUNDING_TOLERANCE : 0);
  }

  // Method will return true if all requested resources are considered to be available.
  @VisibleForTesting
  synchronized boolean areResourcesAvailable(ResourceSet resources) {
    return areResourcesAvailable(resources, /* reserved= */ ImmutableMap.of());
  }

  private synchronized boolean areResourcesAvailable(
      ResourceSet resources, Map<Object, Double> reserved) {
    Preconditions.checkNotNull(availableResources);
    // Comparison below is robust, since any calculation errors will be fixed
    // by the release() method.

    WorkerKey workerKey = resources.getWorkerKey();
    if (workerKey != null && !isWorkerAvailable(workerKey, reserved)) {
      return false;
    }

    if (allowOneActionOnResourceUnavailable
        && usedResources.isEmpty()
        && usedLocalTestCount == 0
        && reserved.isEmpty()
        && resources.getLocalTestCount() > 0) {
      return true;
    }

    if (!isLocalTestCountAvailable(resources.getLocalTestCount(), reserved)) {
      return false;
    }

    for (Map.Entry<String, Double> resource : resources.getResources().entrySet()) {
      if (!isResourceAvailable(resource, reserved)) {
        return false;
      }
    }
    return true;
  }

  private synchronized boolean isWorkerAvailable(
      WorkerKey workerKey, Map<Object, Double> reserved) {
    double reservedWorkers = reserved.getOrDefault(workerKey, 0.0);
    if (reservedWorkers == 0) {
      return workerPool.hasAvailableQuota(workerKey);
    }
    return workerPool.getMaxTotalPerKey(workerKey) - workerPool.getNumActive(workerKey)
        > reservedWorkers;
  }

  private synchronized boolean isLocalTestCountAvailable(
      int requested, Map<Object, Double> reserved) {
    double used = usedLocalTestCount + reserved.getOrDefault(LOCAL_TEST_COUNT, 0.0);
    return isAvailable(availableResources.getLocalTestCount(), used, used, requested);
  }

  private synchronized boolean isResourceAvailable(
      Map.Entry<String, Double> resource, Map<Object, Double> reserved) {
    String key = resource.getKey();
    double reservedAmount = reserved.getOrDefault(key, 0.0);
    double requested = getNeededAmount(resource, reserved);
    return switch (key) {
      case ResourceSet.CPU -> isCpuAvailable(requested, reservedAmount);
      case ResourceSet.MEMORY -> isMemoryAvailable(requested, reservedAmount);
      default -> {
        double used = usedResources.getOrDefault(key, 0.0) + reservedAmount;
        yield isAvailable(availableResources.get(key), used, used, requested);
      }
    };
  }

  /**
   * Returns how much of the requested amount has to be available.
   *
   * <p>Use only MIN_NECESSARY_RATIO of the resource value to check for allocation. This is
   * necessary to account for the fact that most of the requested resource sets use pessimistic
   * estimations. Note that this ratio is used only during comparison - for tracking we will
   * actually mark whole requested amount as used.
   */
  private static double getNecessaryAmount(Map.Entry<String, Double> resource) {
    return resource.getValue()
        * MIN_NECESSARY_RATIO.getOrDefault(resource.getKey(), DEFAULT_MIN_NECESSARY_RATIO);
  }

  /**
   * Returns how much of the requested amount has to be available next to {@code reserved}. Next to
   * a reservation, even one of 0, it is the whole amount, or the older request might no longer fit
   * afterwards.
   */
  private static double getNeededAmount(
      Map.Entry<String, Double> resource, Map<Object, Double> reserved) {
    return reserved.containsKey(resource.getKey())
        ? resource.getValue()
        : getNecessaryAmount(resource);
  }

  private synchronized boolean isCpuAvailable(double requested, double reserved) {
    double available = availableResources.get(ResourceSet.CPU);
    double used = usedResources.getOrDefault(ResourceSet.CPU, 0.0) + reserved;

    if (cpuLoadScheduling) {
      // Allow the first action past the cap when no local action is running.
      if (runningActions != 0 && runningActions >= MAX_ACTIONS_PER_CPU * available) {
        return false;
      }
      return isAvailable(
          available,
          used,
          windowEstimationCpu + machineLoadProvider.getCurrentCpuUsage() + reserved,
          requested);
    }

    return isAvailable(available, used, used, requested);
  }

  private synchronized boolean isMemoryAvailable(double requested, double reserved) {
    double available = availableResources.get(ResourceSet.MEMORY);
    double used = usedResources.getOrDefault(ResourceSet.MEMORY, 0.0) + reserved;

    if (memoryLoadScheduling) {
      double currentUsage = machineLoadProvider.getCurrentMemoryUsageMb();
      if (currentUsage < 0) {
        return isAvailable(available, used, used, requested);
      }
      double windowEstimation = windowEstimationMemory + reserved;
      return isAvailable(available, used, windowEstimation + currentUsage, requested);
    }

    return isAvailable(available, used, used, requested);
  }

  @VisibleForTesting
  synchronized int getWaitCount() {
    return localRequests.size()
        + localTestRequests.size()
        + dynamicStandaloneRequests.size()
        + dynamicWorkerRequests.size();
  }

  // Latch which indicates the availability of resources. Also via this latch worker could be passed
  // when it's ready, or the reason why it couldn't be started.
  static class ResourceLatch {
    private final CountDownLatch latch;
    private Worker worker;
    @Nullable private IOException failure;

    public ResourceLatch(CountDownLatch latch, Worker worker) {
      this.latch = latch;
      this.worker = worker;
    }

    public CountDownLatch getLatch() {
      return latch;
    }

    public Worker getWorker() {
      return worker;
    }

    public void setWorker(Worker worker) {
      this.worker = worker;
    }

    /** Returns why the request got no resources, or null if it didn't fail. */
    @Nullable
    public IOException getFailure() {
      return failure;
    }

    public void setFailure(IOException failure) {
      this.failure = failure;
    }
  }
}
