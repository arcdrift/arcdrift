import { describe, expect, it } from 'vitest';
import {
  DEMO_FALLBACK_GRAPH,
  filterGraphByZoomAndDiff
} from '../bridge/ideBridge';
import { C4NodeCard } from '../components/C4NodeCard';
import { ConstraintEdge } from '../components/ConstraintEdge';
import {
  buildReactFlowNodesAndEdges,
  reduceIncomingIdeMessage
} from '../components/canvas/canvasActions';
import { parseFileReference } from '../components/markdown/fileReferences';
import { computeLayeredLayout } from '../layout/elkLayout';
import { ArcGraph } from '../types/bridge';

describe('Holistic audit fixes & node resizing regressions', () => {
  it('safely ignores malformed or null incoming bridge messages and normalizes missing arrays', () => {
    const baseState = {
      graph: DEMO_FALLBACK_GRAPH,
      statusToast: 'Ready',
      theme: 'dark' as const,
      agentBaseUrl: 'http://127.0.0.1:1234/v1',
      agentModel: 'test',
      agentApiKey: '',
      agentHasSavedApiKey: false,
      agentMaxTurns: 25,
      agentModels: [] as string[],
      agentRunning: true,
      agentSteps: []
    };

    expect(() => reduceIncomingIdeMessage(baseState, null as never)).not.toThrow();
    expect(() => reduceIncomingIdeMessage(baseState, { type: 'AGENT_STEP' } as never)).not.toThrow();
    expect(() =>
      reduceIncomingIdeMessage(baseState, { type: 'AGENT_MODELS_LOADED', baseUrl: 'x' } as never)
    ).not.toThrow();

    const normalized = reduceIncomingIdeMessage(baseState, {
      type: 'GRAPH_UPDATED',
      graph: {
        projectName: 'partial',
        nodes: [
          {
            id: 'a.B',
            label: 'B',
            c4Level: 'L3_COMPONENT',
            kind: 'CLASS',
            diffStatus: 'UNCHANGED'
          }
        ]
      } as never
    });
    expect(normalized.graph.nodes[0].stereotypes).toEqual([]);
    expect(normalized.graph.nodes[0].members).toEqual([]);
    expect(normalized.graph.nodes[0].contracts).toEqual([]);
    expect(normalized.graph.edges).toEqual([]);
    expect(normalized.graph.rules).toEqual([]);
  });

  it('guards computeLayeredLayout against NaN and Infinity layout coordinates', async () => {
    const graph: ArcGraph = {
      projectName: 'nan-guard',
      metadata: {},
      nodes: [
        {
          id: 'com.acme.A',
          label: 'A',
          c4Level: 'L3_COMPONENT',
          kind: 'CLASS',
          stereotypes: [],
          members: [],
          contracts: [],
          diffStatus: 'UNCHANGED',
          layoutX: Number.NaN,
          layoutY: Number.POSITIVE_INFINITY
        }
      ],
      edges: [],
      rules: []
    };

    const { positions } = await computeLayeredLayout(graph, true);
    expect(Number.isFinite(positions['com.acme.A'].x)).toBe(true);
    expect(Number.isFinite(positions['com.acme.A'].y)).toBe(true);
  });

  it('rejects parent-directory traversal in parseFileReference', () => {
    expect(parseFileReference('../../etc/passwd.json', DEMO_FALLBACK_GRAPH.nodes)).toBeNull();
    expect(parseFileReference('src/../secret.ts', DEMO_FALLBACK_GRAPH.nodes)).toBeNull();
  });

  it('retains L2_CONTAINER parents whose L3_COMPONENT children match search query', () => {
    const graph: ArcGraph = {
      projectName: 'l2-search',
      metadata: {},
      nodes: [
        {
          id: 'com.acme.billing',
          label: 'billing',
          c4Level: 'L2_CONTAINER',
          kind: 'PACKAGE',
          stereotypes: [],
          members: [],
          contracts: [],
          diffStatus: 'UNCHANGED'
        },
        {
          id: 'com.acme.billing.InvoiceController',
          label: 'InvoiceController',
          c4Level: 'L3_COMPONENT',
          kind: 'REST_CONTROLLER',
          parentId: 'com.acme.billing',
          stereotypes: [],
          members: [],
          contracts: [],
          diffStatus: 'UNCHANGED'
        }
      ],
      edges: [],
      rules: []
    };

    const filtered = filterGraphByZoomAndDiff(graph, 'L2_CONTAINER', false, 'InvoiceController');
    expect(filtered.nodes.map((n) => n.id)).toEqual(['com.acme.billing']);
  });

  it('supports NodeResizer and wraps long endpoint paths in C4NodeCard', () => {
    const { nodes } = buildReactFlowNodesAndEdges(
      DEMO_FALLBACK_GRAPH,
      {},
      {},
      false,
      () => {},
      () => {}
    );
    expect(nodes[0].style).toEqual({ width: 300 });

    const longNode = {
      ...DEMO_FALLBACK_GRAPH.nodes[0],
      contracts: [
        {
          protocol: 'REST',
          methodOrAction: 'GET',
          pathOrTopic: '/v2/organizations/{organizationId}/billing/subscription',
          role: 'CONSUMER' as const
        }
      ]
    };
    const element = C4NodeCard({
      id: longNode.id,
      type: 'c4Card',
      selected: true,
      data: { arcNode: longNode }
    } as never) as unknown as { props: { children: unknown[] } };

    const serializedTree = JSON.stringify(element);
    expect(serializedTree).toContain('"overflowWrap":"anywhere"');
    expect(serializedTree).toContain('"isVisible":true');
  });

  it('packs disconnected components and isolated nodes into a 2D grid instead of a single horizontal strip', async () => {
    const nodes = Array.from({ length: 36 }, (_, idx) => ({
      id: `com.acme.pkg${idx}`,
      label: `pkg${idx}`,
      c4Level: 'L2_CONTAINER' as const,
      kind: 'PACKAGE' as const,
      stereotypes: [],
      members: [],
      contracts: [],
      diffStatus: 'UNCHANGED' as const
    }));
    const { positions } = await computeLayeredLayout(
      { projectName: 'grid-pack', metadata: {}, nodes, edges: [], rules: [] },
      false
    );
    const xs = Object.values(positions).map((p) => p.x);
    const ys = Object.values(positions).map((p) => p.y);
    const width = Math.max(...xs) - Math.min(...xs);
    const height = Math.max(...ys) - Math.min(...ys);
    expect(width).toBeLessThan(3000);
    expect(height).toBeGreaterThan(500);
  });

  it('handles SCAN_IN_PROGRESS without showing DEMO_FALLBACK_GRAPH 5 nodes', () => {
    const baseState = {
      graph: DEMO_FALLBACK_GRAPH,
      statusToast: 'Ready',
      theme: 'dark' as const,
      agentBaseUrl: 'http://127.0.0.1:1234/v1',
      agentModel: 'test',
      agentApiKey: '',
      agentHasSavedApiKey: false,
      agentMaxTurns: 25,
      agentModels: [] as string[],
      agentRunning: false,
      agentSteps: []
    };
    const scanningState = reduceIncomingIdeMessage(baseState, {
      type: 'SCAN_IN_PROGRESS',
      projectName: 'tolgee-platform'
    });
    expect(scanningState.scanning).toBe(true);
    expect(scanningState.graph.projectName).toBe('tolgee-platform');
    expect(scanningState.graph.nodes).toEqual([]);

    const doneState = reduceIncomingIdeMessage(scanningState, {
      type: 'GRAPH_UPDATED',
      graph: DEMO_FALLBACK_GRAPH
    });
    expect(doneState.scanning).toBe(false);
    expect(doneState.graph.nodes.length).toBe(5);
  });

  it('compacts multi-endpoint contract labels with maxWidth ellipsis in ConstraintEdge', () => {
    const el = ConstraintEdge({
      id: 'e-contract',
      source: 'a',
      target: 'b',
      sourceX: 100,
      sourceY: 50,
      targetX: 200,
      targetY: 400,
      sourcePosition: 'bottom' as never,
      targetPosition: 'top' as never,
      data: {
        arcEdge: {
          id: 'e-contract',
          sourceId: 'a',
          targetId: 'b',
          kind: 'HTTP_CONTRACT',
          label: 'GET /v2/projects/{projectId}/a, POST /v2/projects/{projectId}/b, PUT /v2/projects/{projectId}/c',
          weight: 1,
          inCycle: false,
          diffStatus: 'UNCHANGED'
        }
      }
    } as never);

    const serialized = JSON.stringify(el);
    expect(serialized).toContain('GET /v2/projects/{projectId}/a (+2)');
    expect(serialized).toContain('"maxWidth":190');
  });
});
