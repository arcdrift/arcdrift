import {
  ArcGraph,
  C4Level,
  DiffStatus,
  IncomingIdeMessage,
  OutgoingIdeMessage
} from '../types/bridge';

declare global {
  interface Window {
    __arcdriftPostMessage?: (payloadJson: string) => void;
    __arcdriftReceiveMessage?: (message: IncomingIdeMessage) => void;
    __arcdriftPendingInbound?: IncomingIdeMessage[];
    __arcdriftPendingOutbound?: string[];
  }
}

/**
 * Pure helper functions for filtering and summarizing an ArcGraph on the canvas.
 * Exported so Vitest unit tests can verify UI/UX model logic deterministically.
 */
export function pluralize(count: number, singular: string, plural?: string): string {
  const word = count === 1 ? singular : (plural ?? `${singular}s`);
  return `${count} ${word}`;
}

export function filterGraphByZoomAndDiff(
  graph: ArcGraph,
  maxZoomLevel: C4Level,
  onlyDiffAndBlast: boolean,
  searchQuery: string = ''
): ArcGraph {
  const levelOrder: Record<C4Level, number> = {
    L1_SYSTEM: 0,
    L2_CONTAINER: 1,
    L3_COMPONENT: 2,
    L4_CODE: 3
  };
  const maxOrdinal = levelOrder[maxZoomLevel];
  const query = searchQuery.trim().toLowerCase();

  const edgeImpactedNodeIds = new Set<string>();
  const allEdgeEndpointIds = new Set<string>();
  for (const e of graph.edges) {
    allEdgeEndpointIds.add(e.sourceId);
    allEdgeEndpointIds.add(e.targetId);
    if (e.diffStatus === 'VIOLATION' || e.inCycle) {
      edgeImpactedNodeIds.add(e.sourceId);
      edgeImpactedNodeIds.add(e.targetId);
    }
  }

  const nodeById = new Map(graph.nodes.map((n) => [n.id, n]));
  const containerCache = new Map<string, string>();
  const resolveEffectiveContainerId = (startId: string): string => {
    const cached = containerCache.get(startId);
    if (cached !== undefined) return cached;
    const visited = new Set<string>([startId]);
    let curr = nodeById.get(startId);
    if (curr && levelOrder[curr.c4Level] <= maxOrdinal) {
      containerCache.set(startId, curr.id);
      return curr.id;
    }
    let candidate = startId;
    while (curr?.parentId && !visited.has(curr.parentId)) {
      visited.add(curr.parentId);
      const parent = nodeById.get(curr.parentId);
      if (!parent) break;
      if (levelOrder[parent.c4Level] <= maxOrdinal) {
        candidate = parent.id;
        break;
      }
      curr = parent;
    }
    containerCache.set(startId, candidate);
    return candidate;
  };

  const containerIdsWithImpactedDescendants = new Set<string>();
  if (onlyDiffAndBlast) {
    for (const n of graph.nodes) {
      const isNodeImpacted =
        n.diffStatus !== 'UNCHANGED' ||
        n.kind === 'GHOST_SPEC' ||
        edgeImpactedNodeIds.has(n.id);
      if (!isNodeImpacted) continue;
      const visited = new Set<string>([n.id]);
      let pId = n.parentId;
      while (pId && !visited.has(pId)) {
        visited.add(pId);
        containerIdsWithImpactedDescendants.add(pId);
        pId = nodeById.get(pId)?.parentId;
      }
    }
  }

  const hasComponentNodes = graph.nodes.some(
    (n) => n.c4Level === 'L3_COMPONENT' || n.c4Level === 'L4_CODE'
  );
  const hasPackageContainers = graph.nodes.some((n) => n.kind === 'PACKAGE');
  const containerIdsWithQueryMatch = new Set<string>();
  if (query.length > 0 && maxZoomLevel === 'L2_CONTAINER') {
    for (const n of graph.nodes) {
      const matchId = n.id.toLowerCase().includes(query);
      const matchLabel = n.label.toLowerCase().includes(query);
      const matchStereo = n.stereotypes.some((s) => s.toLowerCase().includes(query));
      if (matchId || matchLabel || matchStereo) {
        const visited = new Set<string>();
        let pid = n.parentId;
        while (pid && !visited.has(pid)) {
          visited.add(pid);
          containerIdsWithQueryMatch.add(pid);
          pid = nodeById.get(pid)?.parentId;
        }
      }
    }
  }

  const visibleNodes = graph.nodes.filter((n) => {
    const isRootPolyglotClientInL2 =
      maxZoomLevel === 'L2_CONTAINER' &&
      hasPackageContainers &&
      !n.parentId &&
      (n.kind === 'TS_CLIENT' || n.kind === 'PYTHON_CONSUMER');
    if (levelOrder[n.c4Level] > maxOrdinal && !isRootPolyglotClientInL2) return false;
    // Hide unconnected L2 package container nodes when viewing L3/L4 component diagrams
    if (
      maxOrdinal >= levelOrder.L3_COMPONENT &&
      hasComponentNodes &&
      n.kind === 'PACKAGE' &&
      !allEdgeEndpointIds.has(n.id)
    ) {
      return false;
    }
    if (
      onlyDiffAndBlast &&
      n.diffStatus === 'UNCHANGED' &&
      n.kind !== 'GHOST_SPEC' &&
      !edgeImpactedNodeIds.has(n.id) &&
      !containerIdsWithImpactedDescendants.has(n.id)
    ) {
      return false;
    }
    if (query.length > 0) {
      const matchId = n.id.toLowerCase().includes(query);
      const matchLabel = n.label.toLowerCase().includes(query);
      const matchStereo = n.stereotypes.some((s) => s.toLowerCase().includes(query));
      return matchId || matchLabel || matchStereo || containerIdsWithQueryMatch.has(n.id);
    }
    return true;
  });

  const visibleIds = new Set(visibleNodes.map((n) => n.id));
  const visibleEdges = graph.edges.filter(
    (e) => visibleIds.has(e.sourceId) && visibleIds.has(e.targetId)
  );

  // If viewing L2_CONTAINER and edges exist between child components, roll up edges, status, contracts, and members to parent containers
  if (maxZoomLevel === 'L2_CONTAINER' && graph.edges.length > 0) {
    const containerEdgesMap = new Map<string, typeof graph.edges[number]>();
    const violationsByEdgeKey = new Map<string, Set<string>>();
    for (const e of graph.edges) {
      const srcParent = resolveEffectiveContainerId(e.sourceId);
      const tgtParent = resolveEffectiveContainerId(e.targetId);
      if (srcParent !== tgtParent && visibleIds.has(srcParent) && visibleIds.has(tgtParent)) {
        const key = `${srcParent}->${tgtParent}`;
        if (e.violations && e.violations.length > 0) {
          let vSet = violationsByEdgeKey.get(key);
          if (!vSet) {
            vSet = new Set<string>();
            violationsByEdgeKey.set(key, vSet);
          }
          for (const v of e.violations) vSet.add(v);
        }
        const existing = containerEdgesMap.get(key);
        if (!existing) {
          containerEdgesMap.set(key, {
            ...e,
            id: `l2-${srcParent}-${tgtParent}`,
            sourceId: srcParent,
            targetId: tgtParent
          });
        } else {
          const isViolation = existing.diffStatus === 'VIOLATION' || e.diffStatus === 'VIOLATION';
          containerEdgesMap.set(key, {
            ...(e.diffStatus === 'VIOLATION' ? e : existing),
            id: `l2-${srcParent}-${tgtParent}`,
            sourceId: srcParent,
            targetId: tgtParent,
            inCycle: existing.inCycle || e.inCycle,
            diffStatus: isViolation ? 'VIOLATION' : existing.diffStatus
          });
        }
      }
    }
    for (const [key, vSet] of violationsByEdgeKey) {
      const edge = containerEdgesMap.get(key);
      if (edge) {
        edge.violations = Array.from(vSet);
      }
    }

    const rolledUpEdges = Array.from(containerEdgesMap.values());
    const connectedContainerIds = new Set<string>();
    for (const e of rolledUpEdges) {
      connectedContainerIds.add(e.sourceId);
      connectedContainerIds.add(e.targetId);
    }

    const childrenByParent = new Map<string, typeof graph.nodes>();
    for (const n of graph.nodes) {
      if (n.parentId) {
        const list = childrenByParent.get(n.parentId) ?? [];
        list.push(n);
        childrenByParent.set(n.parentId, list);
      }
    }

    const enrichedContainers = visibleNodes
      .filter((n) => {
        const children = childrenByParent.get(n.id) ?? [];
        // Hide empty ancestor packages (like `com.acme`) that have no direct classes and no edges
        if (n.kind === 'PACKAGE' && children.length === 0 && !connectedContainerIds.has(n.id)) {
          return false;
        }
        return true;
      })
      .map((n) => {
        const children = childrenByParent.get(n.id) ?? [];
        if (children.length === 0) return n;
        const childViolations = Array.from(
          new Set([
            ...(n.violations ?? []),
            ...children.flatMap((c) => c.violations ?? [])
          ])
        );
        const hasChildViolation =
          n.diffStatus === 'VIOLATION' ||
          childViolations.length > 0 ||
          children.some((c) => c.diffStatus === 'VIOLATION');
        const childMembers =
          n.members.length > 0
            ? n.members
            : children.map((c) => ({
                name: c.label,
                kind: 'COMPONENT',
                typeOrSignature: ` (${c.kind.replace(/_/g, ' ').toLowerCase()})`,
                visibility: 'public'
              }));
        const childContracts =
          n.contracts.length > 0
            ? n.contracts
            : children.flatMap((c) => c.contracts ?? []);
        return {
          ...n,
          parentId: n.parentId && n.parentId !== n.id ? n.parentId : undefined,
          diffStatus: hasChildViolation ? ('VIOLATION' as const) : n.diffStatus,
          violations: childViolations,
          members: childMembers,
          contracts: childContracts,
          source: n.source ?? children.find((c) => c.source)?.source
        };
      });

    const finalContainerIds = new Set(enrichedContainers.map((n) => n.id));
    const sanitizedContainers = enrichedContainers.map((n) =>
      n.parentId && !finalContainerIds.has(n.parentId) ? { ...n, parentId: undefined } : n
    );

    return {
      ...graph,
      nodes: sanitizedContainers,
      edges: rolledUpEdges
    };
  }

  const sanitizedVisibleNodes = visibleNodes.map((n) =>
    n.parentId && (!visibleIds.has(n.parentId) || n.parentId === n.id)
      ? { ...n, parentId: undefined }
      : n
  );

  return {
    ...graph,
    nodes: sanitizedVisibleNodes,
    edges: visibleEdges
  };
}

export const DEFAULT_MAX_CANVAS_NODES = 250;
export const DEFAULT_MAX_CANVAS_EDGES = 600;

const initialZoomCache = new WeakMap<ArcGraph, C4Level>();
const metricsCache = new WeakMap<ArcGraph, CanvasHealthMetrics>();

function selectTopK<T>(items: T[], k: number, scoreFn: (item: T) => number): T[] {
  if (items.length <= k) return items;
  if (k <= 0) return [];
  // Bounded min-heap of size k: O(N log K) without sorting all N items; ties favor earlier index
  const heap: { item: T; score: number; idx: number }[] = [];
  const isHigherPriority = (
    a: { score: number; idx: number },
    b: { score: number; idx: number }
  ) => a.score > b.score || (a.score === b.score && a.idx < b.idx);
  const siftUp = (idx: number) => {
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      if (!isHigherPriority(heap[parent], heap[idx])) break;
      const tmp = heap[parent];
      heap[parent] = heap[idx];
      heap[idx] = tmp;
      idx = parent;
    }
  };
  const siftDown = (idx: number) => {
    const len = heap.length;
    while (true) {
      let smallest = idx;
      const left = idx * 2 + 1;
      const right = idx * 2 + 2;
      if (left < len && isHigherPriority(heap[smallest], heap[left])) smallest = left;
      if (right < len && isHigherPriority(heap[smallest], heap[right])) smallest = right;
      if (smallest === idx) break;
      const tmp = heap[idx];
      heap[idx] = heap[smallest];
      heap[smallest] = tmp;
      idx = smallest;
    }
  };
  for (let i = 0; i < items.length; i++) {
    const score = scoreFn(items[i]);
    if (heap.length < k) {
      heap.push({ item: items[i], score, idx: i });
      siftUp(heap.length - 1);
    } else {
      const candidate = { item: items[i], score, idx: i };
      if (isHigherPriority(candidate, heap[0])) {
        heap[0] = candidate;
        siftDown(0);
      }
    }
  }
  heap.sort((a, b) => b.score - a.score || a.idx - b.idx);
  return heap.map((entry) => entry.item);
}

/**
 * Picks an initial C4 zoom level that keeps large monorepos responsive without freezing layout/DOM.
 * Uses only levels exposed in SpecToolbar (`L2_CONTAINER` / `L3_COMPONENT`) so the selector and graph stay in sync.
 */
export function selectInitialZoomLevel(graph: ArcGraph): C4Level {
  const cached = initialZoomCache.get(graph);
  if (cached) return cached;
  let hasComponentNodes = false;
  for (const n of graph.nodes) {
    if (n.c4Level === 'L3_COMPONENT' || n.c4Level === 'L4_CODE') {
      hasComponentNodes = true;
      break;
    }
  }
  const edgeEndpoints = hasComponentNodes ? new Set<string>() : null;
  if (edgeEndpoints) {
    for (const e of graph.edges) {
      edgeEndpoints.add(e.sourceId);
      edgeEndpoints.add(e.targetId);
    }
  }
  let l3Count = 0;
  let result: C4Level = 'L3_COMPONENT';
  for (const n of graph.nodes) {
    if (n.c4Level === 'L4_CODE') continue;
    if (hasComponentNodes && n.kind === 'PACKAGE' && !edgeEndpoints!.has(n.id)) continue;
    l3Count++;
    if (l3Count > 150) {
      result = 'L2_CONTAINER';
      break;
    }
  }
  initialZoomCache.set(graph, result);
  return result;
}

export interface BoundedCanvasGraph {
  graph: ArcGraph;
  truncatedNodes: number;
  truncatedEdges: number;
}

/**
 * Caps the rendered node and edge counts so Dagre layout and React Flow DOM rendering stay
 * responsive on multi-thousand-node repositories, prioritizing violations, diffs, and contracts.
 */
export function capGraphForCanvas(
  graph: ArcGraph,
  maxNodes: number = DEFAULT_MAX_CANVAS_NODES,
  maxEdges: number = DEFAULT_MAX_CANVAS_EDGES
): BoundedCanvasGraph {
  if (graph.nodes.length <= maxNodes && graph.edges.length <= maxEdges) {
    return { graph, truncatedNodes: 0, truncatedEdges: 0 };
  }

  let keptNodes = graph.nodes;
  if (graph.nodes.length > maxNodes) {
    const connectedIds = new Set<string>();
    const cycleNodeIds = new Set<string>();
    const changedEdgeNodeIds = new Set<string>();
    for (const e of graph.edges) {
      connectedIds.add(e.sourceId);
      connectedIds.add(e.targetId);
      if (e.inCycle || e.diffStatus === 'VIOLATION') {
        cycleNodeIds.add(e.sourceId);
        cycleNodeIds.add(e.targetId);
      }
      if (e.diffStatus !== 'UNCHANGED') {
        changedEdgeNodeIds.add(e.sourceId);
        changedEdgeNodeIds.add(e.targetId);
      }
    }
    const scoreNode = (n: ArcGraph['nodes'][number]): number => {
      let score = 0;
      if (n.diffStatus === 'VIOLATION' || (n.violations?.length ?? 0) > 0) score += 1000;
      if (n.diffStatus !== 'UNCHANGED' || n.kind === 'GHOST_SPEC') score += 400;
      if (changedEdgeNodeIds.has(n.id)) score += 300;
      if ((n.contracts?.length ?? 0) > 0) score += 200;
      if (cycleNodeIds.has(n.id)) score += 100;
      if (connectedIds.has(n.id)) score += 50;
      return score;
    };
    keptNodes = selectTopK(graph.nodes, maxNodes, scoreNode);
  }

  const keptIds = new Set(keptNodes.map((n) => n.id));
  const candidateEdges = graph.edges.filter((e) => keptIds.has(e.sourceId) && keptIds.has(e.targetId));
  let keptEdges = candidateEdges;
  if (candidateEdges.length > maxEdges) {
    const scoreEdge = (e: ArcGraph['edges'][number]): number => {
      let score = 0;
      if (e.diffStatus === 'VIOLATION' || (e.violations?.length ?? 0) > 0) score += 1000;
      if (e.kind === 'CONTRACT') score += 300;
      if (e.inCycle) score += 150;
      if (e.diffStatus !== 'UNCHANGED') score += 50;
      return score;
    };
    keptEdges = selectTopK(candidateEdges, maxEdges, scoreEdge);
  }

  return {
    graph: {
      ...graph,
      nodes: keptNodes,
      edges: keptEdges
    },
    truncatedNodes: Math.max(0, graph.nodes.length - keptNodes.length),
    truncatedEdges: Math.max(0, graph.edges.length - keptEdges.length)
  };
}

export interface CanvasHealthMetrics {
  totalNodes: number;
  addedCount: number;
  modifiedCount: number;
  violationCount: number;
  blastImpactedCount: number;
  cycleEdgeCount: number;
  contractCount: number;
}

export function computeCanvasMetrics(graph: ArcGraph): CanvasHealthMetrics {
  const cached = metricsCache.get(graph);
  if (cached) return cached;
  let addedCount = 0;
  let modifiedCount = 0;
  let blastImpactedCount = 0;
  let contractCount = 0;
  let cycleEdgeCount = 0;

  let hasDetailedEdgeViolations = false;
  const nodesCoveredByViolatedEdges = new Set<string>();
  let edgeViolationCount = 0;

  for (const e of graph.edges) {
    if (e.inCycle) cycleEdgeCount++;
    if (e.violations && e.violations.length > 0) hasDetailedEdgeViolations = true;
    if (e.diffStatus === 'VIOLATION') {
      nodesCoveredByViolatedEdges.add(e.sourceId);
      nodesCoveredByViolatedEdges.add(e.targetId);
      edgeViolationCount += Math.max(1, e.violations?.length ?? 1);
    }
  }

  const hasDetailedViolations =
    hasDetailedEdgeViolations || graph.nodes.some((n) => (n.violations?.length ?? 0) > 0);

  let nodeViolationCount = 0;
  for (const n of graph.nodes) {
    if (n.diffStatus === 'ADDED') addedCount++;
    if (n.diffStatus === 'MODIFIED') modifiedCount++;
    if (n.diffStatus === 'VIOLATION') {
      if (!hasDetailedViolations) {
        nodeViolationCount++;
      } else if (!nodesCoveredByViolatedEdges.has(n.id)) {
        nodeViolationCount += Math.max(1, n.violations?.length ?? 1);
      }
    }
    if (n.diffStatus === 'BLAST_IMPACTED') blastImpactedCount++;
    contractCount += n.contracts.length;
  }

  const violationCount = nodeViolationCount + edgeViolationCount;

  const result: CanvasHealthMetrics = {
    totalNodes: graph.nodes.length,
    addedCount,
    modifiedCount,
    violationCount,
    blastImpactedCount,
    cycleEdgeCount,
    contractCount
  };
  metricsCache.set(graph, result);
  return result;
}

export function diffStatusBadgeColor(status: DiffStatus): {
  border: string;
  bg: string;
  badgeText: string;
  badgeColor: string;
} {
  switch (status) {
    case 'ADDED':
      return {
        border: '#52525b',
        bg: '#18181b',
        badgeText: '+ ADDED',
        badgeColor: '#a1a1aa'
      };
    case 'MODIFIED':
      return {
        border: '#94949e',
        bg: '#18181b',
        badgeText: '~ MODIFIED',
        badgeColor: '#d4d4d8'
      };
    case 'REMOVED':
      return {
        border: '#3f3f46',
        bg: '#18181b',
        badgeText: '- REMOVED',
        badgeColor: '#94949e'
      };
    case 'VIOLATION':
      return {
        border: '#ef4444',
        bg: '#1c1315',
        badgeText: '! VIOLATION',
        badgeColor: '#f87171'
      };
    case 'BLAST_IMPACTED':
      return {
        border: '#52525b',
        bg: '#18181b',
        badgeText: '⚡ BLAST RADIUS',
        badgeColor: '#cbd5e1'
      };
    default:
      return {
        border: '#27272a',
        bg: '#18181b',
        badgeText: 'CLEAN',
        badgeColor: '#94949e'
      };
  }
}

export function isIdeBridgeConnected(): boolean {
  return typeof window !== 'undefined' && typeof window.__arcdriftPostMessage === 'function';
}

export function sendIdeMessage(msg: OutgoingIdeMessage): void {
  const serialized = JSON.stringify(msg);
  if (typeof window !== 'undefined') {
    if (window.__arcdriftPostMessage) {
      window.__arcdriftPostMessage(serialized);
    } else {
      window.__arcdriftPendingOutbound = window.__arcdriftPendingOutbound || [];
      if (window.__arcdriftPendingOutbound.length >= 50) {
        window.__arcdriftPendingOutbound.shift();
      }
      window.__arcdriftPendingOutbound.push(serialized);
    }
  }
}

export const DEMO_FALLBACK_GRAPH: ArcGraph = {
  projectName: 'commerce-platform',
  metadata: { version: '2.1' },
  rules: [
    {
      id: 'no-controller-to-repo',
      name: 'Controllers Must Not Call Repositories Directly',
      fromPattern: '*.controller.*',
      toPattern: '*.repository.*',
      policy: 'FORBIDDEN',
      rationale: 'Route all persistence mutations through transactional Domain Services.'
    }
  ],
  nodes: [
    {
      id: 'web.checkout.ordersClient',
      label: 'ordersClient.ts',
      c4Level: 'L3_COMPONENT',
      kind: 'TS_CLIENT',
      stereotypes: ['TypeScript Fetch Client'],
      members: [{ name: 'fetchOrder', kind: 'METHOD', typeOrSignature: '(id: string): Promise<OrderDto>', visibility: 'public' }],
      contracts: [
        {
          protocol: 'REST',
          methodOrAction: 'GET',
          pathOrTopic: '/v1/orders/{id}',
          role: 'CONSUMER',
          responseDto: 'OrderDto'
        }
      ],
      diffStatus: 'BLAST_IMPACTED'
    },
    {
      id: 'com.acme.orders.controller.OrderController',
      label: 'OrderController',
      c4Level: 'L3_COMPONENT',
      kind: 'REST_CONTROLLER',
      stereotypes: ['@RestController', '@RequestMapping("/v1/orders")'],
      members: [{ name: 'getOrder', kind: 'ENDPOINT', typeOrSignature: 'GET /v1/orders/{id} -> OrderDto', visibility: 'public' }],
      contracts: [
        {
          protocol: 'REST',
          methodOrAction: 'GET',
          pathOrTopic: '/v1/orders/{id}',
          role: 'PRODUCER',
          responseDto: 'OrderDto'
        }
      ],
      diffStatus: 'MODIFIED'
    },
    {
      id: 'com.acme.orders.service.OrderService',
      label: 'OrderService',
      c4Level: 'L3_COMPONENT',
      kind: 'SERVICE_BEAN',
      stereotypes: ['@Service', '@Transactional'],
      members: [{ name: 'loadOrder', kind: 'METHOD', typeOrSignature: '(id: String): OrderDto', visibility: 'public' }],
      contracts: [],
      diffStatus: 'UNCHANGED'
    },
    {
      id: 'com.acme.orders.repository.OrderRepository',
      label: 'OrderRepository',
      c4Level: 'L3_COMPONENT',
      kind: 'REPOSITORY',
      stereotypes: ['@Repository', 'JpaRepository'],
      members: [{ name: 'findById', kind: 'METHOD', typeOrSignature: '(id: String): OrderEntity?', visibility: 'public' }],
      contracts: [],
      diffStatus: 'VIOLATION'
    },
    {
      id: 'com.acme.orders.port.PaymentGatewayPort',
      label: 'PaymentGatewayPort',
      c4Level: 'L3_COMPONENT',
      kind: 'GHOST_SPEC',
      stereotypes: ['«Ghost Spec Interface»'],
      members: [{ name: 'authorizeCharge', kind: 'METHOD', typeOrSignature: '(amountCents: Long): ChargeToken', visibility: 'public' }],
      contracts: [],
      diffStatus: 'ADDED'
    }
  ],
  edges: [
    {
      id: 'e-http-ts-ctrl',
      sourceId: 'web.checkout.ordersClient',
      targetId: 'com.acme.orders.controller.OrderController',
      kind: 'HTTP_CONTRACT',
      label: 'GET /v1/orders/{id}',
      weight: 1,
      inCycle: false,
      diffStatus: 'BLAST_IMPACTED'
    },
    {
      id: 'e-ctrl-svc',
      sourceId: 'com.acme.orders.controller.OrderController',
      targetId: 'com.acme.orders.service.OrderService',
      kind: 'CALLS',
      label: 'loadOrder()',
      weight: 2,
      inCycle: false,
      diffStatus: 'UNCHANGED'
    },
    {
      id: 'e-svc-repo',
      sourceId: 'com.acme.orders.service.OrderService',
      targetId: 'com.acme.orders.repository.OrderRepository',
      kind: 'DEPENDS_ON',
      label: 'findById()',
      weight: 1,
      inCycle: false,
      diffStatus: 'UNCHANGED'
    },
    {
      id: 'e-violation-ctrl-repo',
      sourceId: 'com.acme.orders.controller.OrderController',
      targetId: 'com.acme.orders.repository.OrderRepository',
      kind: 'FORBIDDEN_RULE',
      label: 'VIOLATION: no-controller-to-repo',
      weight: 1,
      inCycle: false,
      diffStatus: 'VIOLATION'
    },
    {
      id: 'e-svc-ghost',
      sourceId: 'com.acme.orders.service.OrderService',
      targetId: 'com.acme.orders.port.PaymentGatewayPort',
      kind: 'DEPENDS_ON',
      label: 'spec: authorizeCharge()',
      weight: 1,
      inCycle: false,
      diffStatus: 'ADDED'
    }
  ]
};
