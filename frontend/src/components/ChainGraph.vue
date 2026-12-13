<template>
  <div class="chain-canvas">
    <svg :width="layout.width" :height="layout.height">
      <path
        v-for="(edge, index) in layout.edges"
        :key="'e' + index"
        :d="edge.d"
        class="chain-edge"
        :class="{ route: edge.kind === 'route' }"
      />
      <text
        v-for="(edge, index) in layout.edges"
        v-show="edge.label"
        :key="'l' + index"
        class="chain-edge-label"
        :x="edge.labelX"
        :y="edge.labelY"
      >{{ edge.label }}</text>
      <g
        v-for="node in layout.nodes"
        :key="node.id"
        class="chain-node"
        :class="{ boundary: node.boundary, frontend: node.kind === 'frontend' }"
      >
        <rect
          class="chain-node-box"
          :x="node.x"
          :y="node.y"
          :width="NODE_W"
          :height="NODE_H"
          rx="8"
          :style="{ stroke: node.color }"
        />
        <rect :x="node.x" :y="node.y + 7" width="3" :height="NODE_H - 14" rx="1.5" :fill="node.color" />
        <text class="chain-node-name" :x="node.x + 12" :y="node.y + 18">{{ clip(node.name, 19) }}</text>
        <text class="chain-node-sub" :x="node.x + 12" :y="node.y + 33">{{ clip(node.ownerName, 22) }}</text>
        <template v-if="node.boundary">
          <rect class="chain-db-badge" :x="node.x + NODE_W - 34" :y="node.y + 6" width="28" height="14" rx="4" />
          <text class="chain-db-text" :x="node.x + NODE_W - 27" :y="node.y + 16">DB</text>
        </template>
        <template v-else-if="node.kind === 'frontend'">
          <rect class="chain-fe-badge" :x="node.x + NODE_W - 34" :y="node.y + 6" width="28" height="14" rx="4" />
          <text class="chain-fe-text" :x="node.x + NODE_W - 27" :y="node.y + 16">FE</text>
        </template>
        <title>{{ node.ownerName }}#{{ node.name }} {{ node.signature }}（{{ node.file }}:{{ node.line }}）</title>
      </g>
    </svg>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import type { ArchitectureChainEdge, ArchitectureChainNode } from '../api/architecture';

const props = defineProps<{
  nodes: ArchitectureChainNode[];
  edges: ArchitectureChainEdge[];
}>();

const NODE_W = 190;
const NODE_H = 44;
const GAP_Y = 10;
const COL_GAP = 96;
const PAD = 24;
const DEPTH_COLORS = ['#c98a2e', '#4f86c6', '#5f9e6e', '#b05f8e', '#7d6bc4', '#c26b4f', '#3f9aa8', '#a8873c'];

/** 按展开深度分列，同列按类名排序，保证多次加载的位置稳定 */
const layout = computed(() => {
  const empty = {
    nodes: [] as Array<ArchitectureChainNode & { x: number; y: number; color: string }>,
    edges: [] as Array<{
      d: string;
      kind: ArchitectureChainEdge['kind'];
      label?: string;
      labelX: number;
      labelY: number;
    }>,
    width: 0,
    height: 0
  };
  if (!props.nodes.length) return empty;

  const columns = new Map<number, ArchitectureChainNode[]>();
  for (const node of props.nodes) {
    const column = columns.get(node.depth) ?? [];
    column.push(node);
    columns.set(node.depth, column);
  }
  const positioned = new Map<string, { x: number; y: number }>();
  let maxRows = 0;
  let maxDepth = 0;
  for (const level of [...columns.keys()].sort((a, b) => a - b)) {
    maxDepth = Math.max(maxDepth, level);
    const column = columns.get(level) ?? [];
    column.sort((a, b) => a.ownerName.localeCompare(b.ownerName) || a.name.localeCompare(b.name));
    maxRows = Math.max(maxRows, column.length);
    column.forEach((node, index) => {
      positioned.set(node.id, {
        x: PAD + level * (NODE_W + COL_GAP),
        y: PAD + index * (NODE_H + GAP_Y)
      });
    });
  }
  const nodes = props.nodes.map((node) => ({
    ...node,
    ...(positioned.get(node.id) ?? { x: PAD, y: PAD }),
    color: node.kind === 'frontend' ? '#4f86c6' : DEPTH_COLORS[node.depth % DEPTH_COLORS.length]
  }));
  const edges: Array<{
    d: string;
    kind: ArchitectureChainEdge['kind'];
    label?: string;
    labelX: number;
    labelY: number;
  }> = [];
  for (const edge of props.edges) {
    const from = positioned.get(edge.from);
    const to = positioned.get(edge.to);
    if (!from || !to) continue;
    const x1 = from.x + NODE_W;
    const y1 = from.y + NODE_H / 2;
    const x2 = to.x;
    const y2 = to.y + NODE_H / 2;
    const mid = (x1 + x2) / 2;
    edges.push({
      d: `M${x1},${y1} C${mid},${y1} ${mid},${y2} ${x2},${y2}`,
      kind: edge.kind,
      label: edge.kind === 'route' ? 'HTTP' : undefined,
      labelX: mid,
      labelY: (y1 + y2) / 2 - 4
    });
  }
  return {
    nodes,
    edges,
    width: PAD * 2 + maxDepth * (NODE_W + COL_GAP) + NODE_W,
    height: PAD * 2 + Math.max(1, maxRows) * (NODE_H + GAP_Y) - GAP_Y
  };
});

function clip(text: string, max: number): string {
  return text.length > max ? `${text.slice(0, max - 1)}…` : text;
}
</script>

<style scoped>
.chain-canvas {
  flex: 1;
  overflow: auto;
  min-height: 0;
}

.chain-edge {
  fill: none;
  stroke: #d97757;
  stroke-opacity: 0.55;
  stroke-width: 1.4;
}

.chain-edge.route {
  stroke: #4f86c6;
  stroke-opacity: 0.8;
  stroke-dasharray: 5 4;
}

.chain-edge-label {
  fill: #4f86c6;
  font-size: 8.5px;
  text-anchor: middle;
  paint-order: stroke;
  stroke: var(--surface);
  stroke-width: 3px;
}

.chain-node-box {
  fill: var(--surface);
  stroke-width: 1.2;
}

.chain-node.boundary .chain-node-box {
  stroke-width: 1.8;
  stroke-dasharray: 5 3;
}

.chain-node.frontend .chain-node-box {
  fill: color-mix(in srgb, #4f86c6 7%, var(--surface));
}

.chain-node-name {
  font-size: 11px;
  fill: var(--text);
}

.chain-node-sub {
  font-size: 9.5px;
  fill: var(--text-secondary);
}

.chain-db-badge {
  fill: #2f3b32;
  stroke: #5f9e6e;
  stroke-width: 1;
}

.chain-db-text {
  font-size: 9px;
  font-weight: 600;
  fill: #7fc08f;
}

.chain-fe-badge {
  fill: #26384a;
  stroke: #4f86c6;
  stroke-width: 1;
}

.chain-fe-text {
  font-size: 9px;
  font-weight: 600;
  fill: #8fc1ef;
}
</style>
