import dagre from '@dagrejs/dagre';
import { ArcGraph, ArcNode } from '../types/bridge';

export interface PositionedArcGraph {
  positions: Record<string, { x: number; y: number }>;
}

const NODE_CARD_WIDTH = 300;

function estimateNodeCardHeight(n: ArcNode): number {
  let h = 132;
  if (n.contracts && n.contracts.length > 0) {
    const visible = n.contracts.slice(0, 2);
    for (const c of visible) {
      const len = (c.methodOrAction?.length ?? 0) + 1 + (c.pathOrTopic?.length ?? 0);
      const lines = Math.max(1, Math.ceil(len / 32));
      h += 16 + lines * 16;
    }
    h += n.contracts.length > 2 ? 22 : 6;
  }
  if (n.members && n.members.length > 0) h += 34;
  const vCount = n.violations?.length ?? (n.diffStatus === 'VIOLATION' ? 1 : 0);
  if (vCount > 0) {
    h += 28 + vCount * 52;
  }
  return h;
}

function snap20(v: number, fallback: number): number {
  const finite = Number.isFinite(v) ? v : fallback;
  return Math.round(finite / 20) * 20;
}

function layoutConnectedComponent(
  compNodes: ArcNode[],
  compEdges: ArcGraph['edges'],
  nodeHeights: Record<string, number>
): { positions: Record<string, { x: number; y: number }>; width: number; height: number } {
  const g = new dagre.graphlib.Graph({ multigraph: false, compound: false });
  g.setGraph({
    rankdir: 'TB',
    nodesep: 100,
    edgesep: 60,
    ranksep: 150,
    marginx: 20,
    marginy: 20
  });
  g.setDefaultEdgeLabel(() => ({}));

  for (const n of compNodes) {
    g.setNode(n.id, { width: NODE_CARD_WIDTH, height: nodeHeights[n.id] ?? 132 });
  }
  for (const e of compEdges) {
    if (e.sourceId !== e.targetId) {
      g.setEdge(e.sourceId, e.targetId);
    }
  }
  dagre.layout(g);

  let minX = Number.POSITIVE_INFINITY;
  let minY = Number.POSITIVE_INFINITY;
  let maxX = Number.NEGATIVE_INFINITY;
  let maxY = Number.NEGATIVE_INFINITY;
  const raw: Record<string, { x: number; y: number; h: number }> = {};

  compNodes.forEach((n, idx) => {
    const dagreNode = g.node(n.id);
    const h = nodeHeights[n.id] ?? 132;
    const fx = (idx % 4) * 360;
    const fy = Math.floor(idx / 4) * 240;
    const x = dagreNode && Number.isFinite(dagreNode.x) ? dagreNode.x - NODE_CARD_WIDTH / 2 : fx;
    const y = dagreNode && Number.isFinite(dagreNode.y) ? dagreNode.y - h / 2 : fy;
    raw[n.id] = { x, y, h };
    if (x < minX) minX = x;
    if (y < minY) minY = y;
    if (x + NODE_CARD_WIDTH > maxX) maxX = x + NODE_CARD_WIDTH;
    if (y + h > maxY) maxY = y + h;
  });

  const norm: Record<string, { x: number; y: number }> = {};
  for (const n of compNodes) {
    const r = raw[n.id];
    norm[n.id] = {
      x: snap20(r.x - minX, 0),
      y: snap20(r.y - minY, 0)
    };
  }
  return {
    positions: norm,
    width: Math.max(NODE_CARD_WIDTH, snap20(maxX - minX, NODE_CARD_WIDTH)),
    height: Math.max(140, snap20(maxY - minY, 140))
  };
}

/**
 * Computes layered hierarchical coordinates for an ArcGraph using @dagrejs/dagre (MIT license).
 * Disconnected components and isolated nodes are packed into a balanced 2D grid so large graphs
 * remain readable instead of stretching into a single horizontal strip.
 */
export async function computeLayeredLayout(
  graph: ArcGraph,
  respectManualPositions: boolean = false
): Promise<PositionedArcGraph> {
  if (graph.nodes.length === 0) {
    return { positions: {} };
  }

  try {
    const nodeById = new Map(graph.nodes.map((n) => [n.id, n]));
    const nodeHeights: Record<string, number> = {};
    for (const n of graph.nodes) {
      nodeHeights[n.id] = estimateNodeCardHeight(n);
    }

    const adj = new Map<string, Set<string>>();
    const validEdges = graph.edges.filter(
      (e) => nodeById.has(e.sourceId) && nodeById.has(e.targetId) && e.sourceId !== e.targetId
    );
    for (const e of validEdges) {
      if (!adj.has(e.sourceId)) adj.set(e.sourceId, new Set());
      if (!adj.has(e.targetId)) adj.set(e.targetId, new Set());
      adj.get(e.sourceId)!.add(e.targetId);
      adj.get(e.targetId)!.add(e.sourceId);
    }

    const visited = new Set<string>();
    const multiComponents: ArcNode[][] = [];
    const isolatedNodes: ArcNode[] = [];

    for (const n of graph.nodes) {
      if (visited.has(n.id)) continue;
      const neighbors = adj.get(n.id);
      if (!neighbors || neighbors.size === 0) {
        visited.add(n.id);
        isolatedNodes.push(n);
        continue;
      }
      const comp: ArcNode[] = [];
      const queue: string[] = [n.id];
      let head = 0;
      visited.add(n.id);
      while (head < queue.length) {
        const curr = queue[head++];
        const node = nodeById.get(curr);
        if (node) comp.push(node);
        for (const next of adj.get(curr) ?? []) {
          if (!visited.has(next)) {
            visited.add(next);
            queue.push(next);
          }
        }
      }
      if (comp.length === 1) {
        isolatedNodes.push(comp[0]);
      } else {
        multiComponents.push(comp);
      }
    }

    // Sort larger components first for cleaner 2D bin packing, deterministically by first ID
    multiComponents.sort((a, b) => b.length - a.length || a[0].id.localeCompare(b[0].id));

    const compIndexByNodeId = new Map<string, number>();
    const edgesByCompIndex: ArcGraph['edges'][] = multiComponents.map(() => []);
    multiComponents.forEach((comp, idx) => {
      for (const c of comp) compIndexByNodeId.set(c.id, idx);
    });
    for (const e of validEdges) {
      const srcIdx = compIndexByNodeId.get(e.sourceId);
      if (srcIdx !== undefined && srcIdx === compIndexByNodeId.get(e.targetId)) {
        edgesByCompIndex[srcIdx].push(e);
      }
    }

    const componentLayouts = multiComponents.map((comp, idx) =>
      layoutConnectedComponent(comp, edgesByCompIndex[idx], nodeHeights)
    );

    const totalArea = componentLayouts.reduce((sum, c) => sum + (c.width + 120) * (c.height + 120), 0);
    const maxCompWidth = componentLayouts.reduce((m, c) => Math.max(m, c.width), 0);
    const targetRowWidth = Math.max(2400, maxCompWidth, Math.ceil(Math.sqrt(totalArea) * 1.35));

    const positions: Record<string, { x: number; y: number }> = {};
    let cursorX = 60;
    let cursorY = 60;
    let rowMaxHeight = 0;
    let overallMaxY = 60;

    for (const comp of componentLayouts) {
      if (cursorX > 60 && cursorX + comp.width > targetRowWidth) {
        cursorX = 60;
        cursorY += rowMaxHeight + 120;
        rowMaxHeight = 0;
      }
      for (const [id, pos] of Object.entries(comp.positions)) {
        positions[id] = {
          x: snap20(cursorX + pos.x, 60),
          y: snap20(cursorY + pos.y, 60)
        };
      }
      cursorX += comp.width + 120;
      rowMaxHeight = Math.max(rowMaxHeight, comp.height);
      overallMaxY = Math.max(overallMaxY, cursorY + comp.height);
    }

    if (isolatedNodes.length > 0) {
      const startY = componentLayouts.length > 0 ? overallMaxY + 140 : 60;
      const cols = Math.min(6, Math.max(2, Math.ceil(Math.sqrt(isolatedNodes.length))));
      let isoRowY = startY;
      for (let rowStart = 0; rowStart < isolatedNodes.length; rowStart += cols) {
        const rowSlice = isolatedNodes.slice(rowStart, rowStart + cols);
        let rowHeight = 0;
        rowSlice.forEach((n, colIdx) => {
          positions[n.id] = {
            x: snap20(60 + colIdx * (NODE_CARD_WIDTH + 80), 60),
            y: snap20(isoRowY, 60)
          };
          rowHeight = Math.max(rowHeight, nodeHeights[n.id] ?? 132);
        });
        isoRowY += rowHeight + 80;
      }
    }

    if (respectManualPositions) {
      for (const n of graph.nodes) {
        if (Number.isFinite(n.layoutX) && Number.isFinite(n.layoutY)) {
          positions[n.id] = { x: n.layoutX as number, y: n.layoutY as number };
        }
      }
    }

    return { positions };
  } catch {
    const fallback: Record<string, { x: number; y: number }> = {};
    const cols = Math.min(6, Math.max(2, Math.ceil(Math.sqrt(graph.nodes.length))));
    graph.nodes.forEach((n, idx) => {
      fallback[n.id] = {
        x: Math.round(((idx % cols) * 380 + 60) / 20) * 20,
        y: Math.round((Math.floor(idx / cols) * 280 + 60) / 20) * 20
      };
    });
    return { positions: fallback };
  }
}

export const computeElkLayout = computeLayeredLayout;
