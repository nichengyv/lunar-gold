import http, { unwrap } from './http';
import type { ApiResponse } from '../types/api';

/** 链路节点；boundary 表示已到 Repository/DB 边界，kind=frontend 表示前端调用点 */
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
  kind: 'method' | 'frontend';
}

export interface ArchitectureChainEdge {
  from: string;
  to: string;
  kind: 'call' | 'route';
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

/** 单文件链路：controller 类从所有入口展开，普通类从类方法展开，前端文件从前端调用桥接到 Controller */
export interface ArchitectureFileChain {
  file: string;
  type: string | null;
  typeName: string | null;
  mode: 'entry' | 'method' | 'frontend' | 'none';
  nodes: ArchitectureChainNode[];
  edges: ArchitectureChainEdge[];
  truncated: boolean;
  stats: ArchitectureChainStats;
  /** 前端文件里没有匹配到唯一后端路由的调用点数量 */
  unmatchedRoutes: number;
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
