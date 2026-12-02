import http, { unwrap } from './http';
import type { ApiResponse } from '../types/api';

/** 链路节点；boundary 表示已到 Repository/DB 边界，不再向下展开 */
export interface ArchitectureChainNode {
  id: string;
  name: string;
  signature: string;
  owner: string;
  ownerName: string;
  packageName: string;
  file: string;
  line: number;
  depth: number;
  boundary: boolean;
}

export interface ArchitectureChainEdge {
  from: string;
  to: string;
  kind: 'call';
  line: number;
  confidence: number;
  argCount: number;
}

export interface ArchitectureChainStats {
  methods: number;
  visited: number;
  boundaryHits: number;
  unresolvedCalls: number;
  version: string;
}

/** 单文件链路：controller 类从所有入口展开，普通类从类方法展开 */
export interface ArchitectureFileChain {
  file: string;
  type: string | null;
  typeName: string | null;
  mode: 'entry' | 'method' | 'none';
  nodes: ArchitectureChainNode[];
  edges: ArchitectureChainEdge[];
  truncated: boolean;
  stats: ArchitectureChainStats;
}

export function getArchitectureFileChain(
  projectId: number,
  file: string,
  options: { method?: string; depth?: number; maxNodes?: number; maxRoots?: number } = {}
): Promise<ArchitectureFileChain> {
  return http
    .get<never, ApiResponse<ArchitectureFileChain>>(`/api/projects/${projectId}/architecture/file-chain`, {
      params: {
        file,
        method: options.method || undefined,
        depth: options.depth ?? 8,
        maxNodes: options.maxNodes ?? 300,
        maxRoots: options.maxRoots ?? 8
      }
    })
    .then(unwrap);
}
