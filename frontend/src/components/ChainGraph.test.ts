import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import ChainGraph from './ChainGraph.vue';
import type { ArchitectureChainEdge, ArchitectureChainNode } from '../api/architecture';

function node(overrides: Partial<ArchitectureChainNode>): ArchitectureChainNode {
  return {
    id: 'm:demo.Controller#list()',
    name: 'list',
    signature: 'list()',
    owner: 'demo.Controller',
    ownerName: 'Controller',
    packageName: 'demo',
    file: 'src/main/java/demo/Controller.java',
    line: 10,
    depth: 1,
    boundary: false,
    kind: 'method',
    ...overrides
  };
}

describe('ChainGraph', () => {
  it('draws frontend node and dashed HTTP route edge', () => {
    const nodes: ArchitectureChainNode[] = [
      node({
        id: 'fe:src/api/orders.ts:12:GET /api/orders',
        name: 'loadOrders',
        signature: 'GET /api/orders',
        owner: 'src/api/orders.ts',
        ownerName: 'orders.ts',
        file: 'src/api/orders.ts',
        line: 12,
        depth: 0,
        kind: 'frontend'
      }),
      node({})
    ];
    const edges: ArchitectureChainEdge[] = [
      { from: nodes[0].id, to: nodes[1].id, kind: 'route', line: 12, confidence: 1, argCount: 0 }
    ];

    const wrapper = mount(ChainGraph, { props: { nodes, edges } });

    expect(wrapper.find('.chain-node.frontend').exists()).toBe(true);
    expect(wrapper.find('.chain-edge.route').exists()).toBe(true);
    expect(wrapper.text()).toContain('HTTP');
    expect(wrapper.text()).toContain('FE');
  });
});
