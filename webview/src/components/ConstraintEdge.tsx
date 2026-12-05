import React from 'react';
import { BaseEdge, EdgeLabelRenderer, EdgeProps, getBezierPath } from '@xyflow/react';
import { ArcEdge } from '../types/bridge';

export interface ConstraintEdgeData extends Record<string, unknown> {
  arcEdge: ArcEdge;
}

const MONO_FONT =
  "'JetBrains Mono', ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace";

export const ConstraintEdge: React.FC<EdgeProps> = ({
  id,
  sourceX,
  sourceY,
  targetX,
  targetY,
  sourcePosition,
  targetPosition,
  markerEnd,
  data
}) => {
  const edgeData = data as ConstraintEdgeData | undefined;
  const arcEdge = edgeData?.arcEdge;

  const idHash = id.split('').reduce((acc, ch) => (acc * 31 + ch.charCodeAt(0)) | 0, 0);
  const isMultiLayerSpan = Math.abs(targetY - sourceY) > 240;
  const curvature = 0.25 + (Math.abs(idHash) % 4) * 0.08;

  const [edgePath, rawLabelX, rawLabelY] = getBezierPath({
    sourceX,
    sourceY,
    sourcePosition,
    targetX,
    targetY,
    targetPosition,
    curvature
  });

  // Place label at edge midpoint with a small deterministic stagger for long-span edges
  // so multiple edges targeting the same node don't pile their labels at the same pixel.
  const staggerY = isMultiLayerSpan ? ((Math.abs(idHash) % 5) - 2) * 18 : 0;
  const labelX = rawLabelX;
  const labelY = rawLabelY + staggerY;

  const isViolation =
    arcEdge?.diffStatus === 'VIOLATION' || arcEdge?.kind === 'FORBIDDEN_RULE';
  const isCycle = arcEdge?.inCycle === true;
  const isContract = arcEdge?.kind === 'HTTP_CONTRACT';

  const strokeColor = isViolation || isCycle
    ? '#ef4444'
    : isContract
      ? '#71717a'
      : '#52525b';

  const strokeDasharray =
    isViolation || isCycle
      ? '6 4'
      : isContract || arcEdge?.kind === 'IMPLEMENTS'
        ? '4 3'
        : undefined;

  const fullLabel =
    arcEdge?.label ||
    (isViolation ? 'Boundary Violation' : isCycle ? 'Cyclic Dependency' : undefined);

  // Keep violation and multi-endpoint contract pills compact on the edge itself (full text stays in hover tooltip)
  let compactLabel = fullLabel;
  if (isViolation && fullLabel && fullLabel.length > 28) {
    compactLabel = fullLabel.replace(/^(\[[^\]]+\])\s+.*$/, '$1 violation');
  } else if (isContract && fullLabel && fullLabel.includes(', ')) {
    const parts = fullLabel.split(', ').filter(Boolean);
    if (parts.length > 1) {
      compactLabel = `${parts[0]} (+${parts.length - 1})`;
    }
  }

  return (
    <>
      <BaseEdge
        id={id}
        path={edgePath}
        markerEnd={markerEnd}
        style={{
          stroke: strokeColor,
          strokeWidth: isViolation || isCycle ? 2.2 : 1.6,
          strokeDasharray,
          cursor: 'pointer'
        }}
      />
      {compactLabel && (
        <EdgeLabelRenderer>
          <div
            title={fullLabel}
            style={{
              position: 'absolute',
              transform: `translate(-50%, -50%) translate(${labelX}px,${labelY}px)`,
              background: isViolation || isCycle ? '#2a1215' : '#18181b',
              color: isViolation || isCycle ? '#fca5a5' : '#d4d4d8',
              border: `1px solid ${isViolation || isCycle ? '#ef4444' : '#3f3f46'}`,
              borderRadius: 5,
              padding: '2px 8px',
              fontFamily: MONO_FONT,
              fontSize: 12,
              fontWeight: 500,
              pointerEvents: 'all',
              cursor: 'pointer',
              maxWidth: 190,
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
              boxShadow: '0 4px 10px rgba(0, 0, 0, 0.65)',
              zIndex: 30
            }}
            className="nodrag nopan"
          >
            {isViolation && !compactLabel.startsWith('⛔')
              ? `⛔ ${compactLabel}`
              : isCycle && !compactLabel.startsWith('🔄')
                ? `🔄 ${compactLabel}`
                : compactLabel}
          </div>
        </EdgeLabelRenderer>
      )}
    </>
  );
};
