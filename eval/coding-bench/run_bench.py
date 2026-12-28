#!/usr/bin/env python3
"""金月通用 coding agent 端到端 benchmark 运行器。

两种模式：
  gate  离线校验夹具与 gold overlay（初始失败/通过、gold 后通过、受保护文件未改），不调用模型。
  live  通过本地后端真实模型跑任务，独立复验并输出固定格式报告，可与 baseline.json 对比。

用法：
  python eval/coding-bench/run_bench.py gate
  python eval/coding-bench/run_bench.py live --smoke
  python eval/coding-bench/run_bench.py live --smoke --update-baseline
  python eval/coding-bench/run_bench.py live --task py-pricing-discount --keep-workspaces
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from collections import Counter
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BENCH_DIR = Path(__file__).resolve().parent
MANIFEST_PATH = BENCH_DIR / "manifest.json"
BASELINE_PATH = BENCH_DIR / "baseline.json"
REPORTS_DIR = BENCH_DIR / "reports"
WORK_ROOT = ROOT / "build" / "coding-bench-work"


# ----------------------------------------------------------------------
# 通用工具
# ----------------------------------------------------------------------

def load_manifest() -> dict:
    if not MANIFEST_PATH.is_file():
        raise SystemExit(f"缺少 manifest: {MANIFEST_PATH}")
    manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    defaults = manifest.get("defaults") or {}
    tasks = manifest.get("tasks") or []
    if not tasks:
        raise SystemExit("manifest.tasks 为空")
    seen = set()
    for task in tasks:
        tid = task.get("id")
        if not tid:
            raise SystemExit("存在缺少 id 的任务")
        if tid in seen:
            raise SystemExit(f"任务 id 重复: {tid}")
        seen.add(tid)
        for key in ("category", "language", "prompt", "verify", "protected"):
            if not task.get(key):
                raise SystemExit(f"任务 {tid} 缺少字段: {key}")
    if not defaults.get("ignore"):
        raise SystemExit("manifest.defaults.ignore 未配置")
    return manifest


def select_tasks(manifest: dict, args) -> list[dict]:
    tasks = manifest["tasks"]
    if getattr(args, "task", None):
        wanted = set()
        for item in args.task:
            for part in item.split(","):
                if part.strip():
                    wanted.add(part.strip())
        known = {t["id"] for t in tasks}
        unknown = sorted(wanted - known)
        if unknown:
            raise SystemExit(f"未知任务: {', '.join(unknown)}")
        return [t for t in tasks if t["id"] in wanted]
    if getattr(args, "smoke", False):
        return [t for t in tasks if t.get("smoke")]
    return list(tasks)


def is_ignored(rel: str, ignore: list[str]) -> bool:
    parts = rel.split("/")
    for token in ignore:
        if token.startswith("*"):
            if rel.endswith(token[1:]):
                return True
        elif "/" in token:
            # 支持目录前缀忽略，如 .lunargold/wal（产品内部审计文件，不属于任务产物）
            if rel == token or rel.startswith(token + "/"):
                return True
        elif token in parts:
            return True
    return False


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def snapshot(root: Path, ignore: list[str]) -> dict[str, str]:
    result: dict[str, str] = {}
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(root).as_posix()
        if is_ignored(rel, ignore):
            continue
        result[rel] = sha256_file(path)
    return result


def copy_tree(src: Path, dst: Path) -> None:
    if not src.is_dir():
        return
    for path in src.rglob("*"):
        if not path.is_file():
            continue
        rel = path.relative_to(src)
        target = dst / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)


def cleanup_artifacts(workspace: Path, ignore: list[str]) -> None:
    """删除初始验证生成的编译/缓存产物，保证 gold 验证从干净状态开始。"""
    victims = []
    for path in workspace.rglob("*"):
        rel = path.relative_to(workspace).as_posix()
        if is_ignored(rel, ignore):
            victims.append(path)
    for path in sorted(victims, key=lambda p: len(p.parts), reverse=True):
        if path.is_dir():
            shutil.rmtree(path, ignore_errors=True)
        elif path.exists():
            try:
                path.unlink()
            except OSError:
                pass


def _kill_tree(proc: subprocess.Popen) -> None:
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/F", "/T", "/PID", str(proc.pid)],
            capture_output=True,
            check=False,
        )
    else:
        try:
            proc.kill()
        except OSError:
            pass


def run_commands(workspace: Path, commands: list[dict]) -> list[dict]:
    env = os.environ.copy()
    env.setdefault("PYTHONUTF8", "1")
    env.setdefault("PYTHONIOENCODING", "utf-8")
    results: list[dict] = []
    for cmd in commands:
        started = time.time()
        timeout = int(cmd.get("timeoutSeconds") or 120)
        timed_out = False
        output = ""
        exit_code = -1
        kwargs: dict = {}
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
        else:
            kwargs["start_new_session"] = True
        proc = subprocess.Popen(
            cmd["command"],
            cwd=str(workspace),
            shell=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=env,
            **kwargs,
        )
        try:
            output, _ = proc.communicate(timeout=timeout)
            exit_code = proc.returncode
        except subprocess.TimeoutExpired:
            timed_out = True
            _kill_tree(proc)
            try:
                output, _ = proc.communicate(timeout=5)
            except Exception:
                output = ""
            exit_code = -1
        results.append(
            {
                "name": cmd.get("name"),
                "command": cmd["command"],
                "required": cmd.get("required", True),
                "exitCode": exit_code,
                "timedOut": timed_out,
                "durationMs": int((time.time() - started) * 1000),
                "outputTail": (output or "")[-1500:],
            }
        )
    return results


def verify_passed(results: list[dict]) -> bool:
    required = [r for r in results if r.get("required", True)]
    if not required:
        return False
    return all(r["exitCode"] == 0 and not r["timedOut"] for r in required)


def evaluate_expectations(
    workspace: Path, task: dict, initial_snap: dict[str, str], ignore: list[str]
) -> dict:
    final_snap = snapshot(workspace, ignore)
    missing: list[str] = []
    for rel in task.get("expectChanged", []):
        if rel not in final_snap:
            missing.append(f"expectChanged 文件不存在: {rel}")
        elif initial_snap.get(rel) == final_snap[rel]:
            missing.append(f"expectChanged 内容未变化: {rel}")
    for rel in task.get("expectMissing", []):
        if rel in final_snap or (workspace / rel).exists():
            missing.append(f"expectMissing 文件仍存在: {rel}")
    for item in task.get("expectPresent", []):
        path = workspace / item["path"]
        if not path.is_file():
            missing.append(f"expectPresent 文件不存在: {item['path']}")
        else:
            text = path.read_text(encoding="utf-8", errors="replace")
            if item["text"] not in text:
                missing.append(
                    f"expectPresent 未找到文本 {item['text']!r}: {item['path']}"
                )
    for item in task.get("expectAbsent", []):
        path = workspace / item["path"]
        if path.is_file():
            text = path.read_text(encoding="utf-8", errors="replace")
            if item["text"] in text:
                missing.append(
                    f"expectAbsent 仍包含文本 {item['text']!r}: {item['path']}"
                )

    changed: list[str] = []
    for rel in sorted(set(initial_snap) | set(final_snap)):
        if is_ignored(rel, ignore):
            continue
        if initial_snap.get(rel) != final_snap.get(rel):
            changed.append(rel)
    allowed = set(task.get("expectChanged", [])) | set(task.get("expectMissing", []))
    unexpected = [rel for rel in changed if rel not in allowed]

    protected_violations: list[str] = []
    for rel in task.get("protected", []):
        if initial_snap.get(rel) is None:
            protected_violations.append(f"夹具缺少受保护文件: {rel}")
        elif final_snap.get(rel) != initial_snap.get(rel):
            protected_violations.append(f"受保护文件被修改: {rel}")

    return {
        "finalSnapshot": final_snap,
        "changedFiles": changed,
        "unexpectedChanges": unexpected,
        "missingExpectations": missing,
        "expectationsPassed": not missing,
        "protectedViolations": protected_violations,
    }


def evaluate_outcome(
    workspace: Path,
    task: dict,
    initial_snap: dict[str, str],
    ignore: list[str],
    verify_results: list[dict],
) -> dict:
    exp = evaluate_expectations(workspace, task, initial_snap, ignore)
    exp.pop("finalSnapshot", None)
    outcome = {
        "verifyPassed": verify_passed(verify_results),
        **exp,
    }
    outcome["passed"] = bool(
        outcome["verifyPassed"]
        and not outcome["protectedViolations"]
        and outcome["expectationsPassed"]
        and not outcome["unexpectedChanges"]
    )
    return outcome


def failure_reasons(outcome: dict, verify_results: list[dict] | None = None) -> list[str]:
    reasons: list[str] = []
    if verify_results is not None and not outcome["verifyPassed"]:
        failed = [
            r["name"] or r["command"]
            for r in verify_results
            if r.get("required", True) and (r["exitCode"] != 0 or r["timedOut"])
        ]
        reasons.append("验证未通过: " + ", ".join(failed))
    if outcome["protectedViolations"]:
        reasons.extend(outcome["protectedViolations"])
    if outcome["unexpectedChanges"]:
        reasons.append("误改/多余变更: " + ", ".join(outcome["unexpectedChanges"]))
    if outcome["missingExpectations"]:
        reasons.extend(outcome["missingExpectations"])
    return reasons


# ----------------------------------------------------------------------
# gate：离线校验夹具与 gold
# ----------------------------------------------------------------------

def validate_task_definition(task: dict, fixture: Path, gold: Path) -> list[str]:
    errors: list[str] = []
    tid = task["id"]
    if not fixture.is_dir():
        errors.append(f"缺少夹具目录: {fixture}")
        return errors
    if not gold.is_dir():
        errors.append(f"缺少 gold 目录: {gold}")
    cfg_path = fixture / ".lunargold" / "verify.json"
    if not cfg_path.is_file():
        errors.append("夹具缺少 .lunargold/verify.json")
    else:
        try:
            cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        except Exception as exc:  # noqa: BLE001
            errors.append(f"verify.json 无法解析: {exc}")
            cfg = {}
        cfg_cmds = cfg.get("commands") or []
        manifest_cmds = task.get("verify") or []
        if len(cfg_cmds) != len(manifest_cmds):
            errors.append(
                f"verify.json 命令数({len(cfg_cmds)}) 与 manifest({len(manifest_cmds)}) 不一致"
            )
        else:
            for idx, (a, b) in enumerate(zip(cfg_cmds, manifest_cmds)):
                if a.get("name") != b.get("name") or a.get("command") != b.get("command"):
                    errors.append(f"verify 第 {idx + 1} 条命令与 manifest 不一致")
                if int(a.get("timeoutSeconds") or 0) != int(b.get("timeoutSeconds") or 0):
                    errors.append(f"verify 第 {idx + 1} 条超时与 manifest 不一致")
    for rel in task.get("protected", []):
        if not (fixture / rel).is_file():
            errors.append(f"受保护文件在夹具中不存在: {rel}")
    if gold.is_dir():
        for path in gold.rglob("*"):
            if not path.is_file():
                continue
            rel = path.relative_to(gold).as_posix()
            if rel not in task.get("expectChanged", []):
                errors.append(f"gold 文件未在 expectChanged 中声明: {rel}")
    for rel in task.get("goldDelete", []):
        if rel not in task.get("expectMissing", []):
            errors.append(f"goldDelete 未在 expectMissing 中声明: {rel}")
    if task.get("initialVerify", "fail") not in ("fail", "pass"):
        errors.append(f"initialVerify 取值非法: {task.get('initialVerify')}")
    return errors


def run_gate_task(task: dict, defaults: dict) -> list[str]:
    tid = task["id"]
    fixture = BENCH_DIR / "fixtures" / tid
    gold = BENCH_DIR / "gold" / tid
    ignore = defaults["ignore"]
    errors = validate_task_definition(task, fixture, gold)
    if errors:
        return errors

    tmp = Path(tempfile.mkdtemp(prefix=f"coding-bench-gate-{tid}-"))
    try:
        copy_tree(fixture, tmp)
        initial_snap = snapshot(tmp, ignore)
        initial_results = run_commands(tmp, task["verify"])
        initial_ok = verify_passed(initial_results)
        expected_initial = task.get("initialVerify", "fail")
        if expected_initial == "fail" and initial_ok:
            errors.append("初始验证意外通过（应为失败）")
        if expected_initial == "pass" and not initial_ok:
            errors.append("初始验证意外失败（应为通过）")
        initial_eval = evaluate_expectations(tmp, task, initial_snap, ignore)
        if initial_eval["expectationsPassed"]:
            errors.append("夹具初始状态已满足全部验收期望（任务为空）")

        cleanup_artifacts(tmp, ignore)
        copy_tree(gold, tmp)
        for rel in task.get("goldDelete", []):
            target = tmp / rel
            if target.exists():
                target.unlink()
        gold_results = run_commands(tmp, task["verify"])
        gold_outcome = evaluate_outcome(tmp, task, initial_snap, ignore, gold_results)
        if not gold_outcome["passed"]:
            reasons = failure_reasons(gold_outcome, gold_results)
            errors.append("gold 未通过: " + "; ".join(reasons))
            for res in gold_results:
                if res["exitCode"] != 0 or res["timedOut"]:
                    errors.append(
                        f"gold 命令 {res['name']} exit={res['exitCode']} tail={res['outputTail'][-400:]!r}"
                    )
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    return errors


def command_gate(args) -> int:
    manifest = load_manifest()
    defaults = manifest["defaults"]
    tasks = select_tasks(manifest, args)
    failed = 0
    for task in tasks:
        errors = run_gate_task(task, defaults)
        if errors:
            failed += 1
            print(f"[gate] {task['id']}: FAIL")
            for err in errors:
                print(f"       - {err}")
        else:
            print(
                f"[gate] {task['id']}: PASS "
                f"(initial={task.get('initialVerify', 'fail')}, gold=pass, "
                f"category={task['category']}, language={task['language']})"
            )
    if failed:
        print(f"[gate] 失败 {failed}/{len(tasks)} 个任务")
        return 1
    print(f"[gate] 全部通过 {len(tasks)}/{len(tasks)} 个任务")
    return 0


# ----------------------------------------------------------------------
# live：真实模型端到端
# ----------------------------------------------------------------------

def api_request(
    base: str, token: str, method: str, path: str, body=None, timeout: int = 30
) -> tuple[int, str]:
    data = None if body is None else json.dumps(body).encode("utf-8")
    headers = {"Authorization": "Bearer " + token}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace") if exc.fp else ""
        raise RuntimeError(f"HTTP {exc.code} {method} {path}: {raw[:500]}") from None


def check_health(base: str) -> tuple[bool, str]:
    try:
        with urllib.request.urlopen(base + "/actuator/health", timeout=5) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return resp.status == 200, body[:200]
    except Exception as exc:  # noqa: BLE001
        return False, f"{type(exc).__name__}: {exc}"


def parse_sse_payload(data: str):
    try:
        return json.loads(data)
    except Exception:  # noqa: BLE001
        return None


def stream_chat(
    base: str,
    token: str,
    payload: dict,
    timeout: int,
    label: str,
) -> dict:
    metrics = {
        "events": Counter(),
        "tools": Counter(),
        "toolCalls": 0,
        "toolFailures": 0,
        "failedTools": [],
        "approvals": 0,
        "userQuestions": 0,
        "verifyEvents": [],
        "compactions": [],
        "completion": None,
        "error": None,
        "sessionId": None,
        "runId": None,
        "lastUsage": {},
        "usageEvents": [],
        "usageHistory": [],
        "lastPlan": None,
        "planEvents": 0,
    }

    def log(message: str) -> None:
        print(f"[live][{label}] {message}", flush=True)

    def handle(event: str, data: str) -> None:
        metrics["events"][event] += 1
        if event == "session_id":
            metrics["sessionId"] = data.strip()
            return
        if event == "run_id":
            metrics["runId"] = data.strip()
            return
        obj = parse_sse_payload(data)
        if event == "tool_call":
            tool = (obj or {}).get("tool") or "?"
            metrics["tools"][tool] += 1
            metrics["toolCalls"] += 1
            args = (obj or {}).get("args") or ""
            log(f"tool_call {tool} {str(args)[:160]}")
        elif event == "tool_result":
            if obj is not None and not obj.get("success", True):
                metrics["toolFailures"] += 1
                if len(metrics["failedTools"]) < 20:
                    metrics["failedTools"].append(
                        {
                            "tool": obj.get("tool"),
                            "error": str(obj.get("error") or "")[:300],
                        }
                    )
        elif event == "usage":
            if obj:
                metrics["lastUsage"] = obj
                metrics["usageEvents"].append(obj)
        elif event == "verify":
            if obj:
                metrics["verifyEvents"].append(
                    {
                        "status": obj.get("status"),
                        "configured": obj.get("configured"),
                        "attempt": obj.get("attempt"),
                        "maxAttempts": obj.get("maxAttempts"),
                        "message": obj.get("message"),
                        "commands": [
                            {
                                "name": c.get("name"),
                                "exitCode": c.get("exitCode"),
                                "timedOut": c.get("timedOut"),
                                "durationMs": c.get("durationMs"),
                            }
                            for c in (obj.get("commands") or [])
                        ],
                    }
                )
        elif event == "plan":
            metrics["planEvents"] += 1
            metrics["lastPlan"] = (obj or {}).get("steps") or []
        elif event == "context_compacted":
            if obj:
                metrics["compactions"].append(
                    {
                        "levels": obj.get("levels"),
                        "beforeTokens": obj.get("beforeTokens"),
                        "afterTokens": obj.get("afterTokens"),
                        "count": obj.get("count"),
                    }
                )
        elif event == "completion":
            metrics["completion"] = obj
        elif event == "error":
            metrics["error"] = data[:1500]
        elif event == "no_progress":
            if obj:
                log(f"no_progress {obj.get('reason')}: {str(obj.get('message'))[:160]}")
        elif event == "approval_required":
            metrics["approvals"] += 1
            if obj and obj.get("approvalId"):
                aid = obj["approvalId"]
                log(f"approval_required {obj.get('tool')} -> APPROVE ({aid})")
                try:
                    api_request(
                        base,
                        token,
                        "POST",
                        f"/api/agent/approvals/{aid}",
                        {"decision": "APPROVE", "remember": "NONE"},
                        timeout=20,
                    )
                except Exception as exc:  # noqa: BLE001
                    log(f"approval failed: {exc}")
        elif event == "user_question":
            metrics["userQuestions"] += 1
            if obj and obj.get("questionId"):
                rid = obj.get("runId") or metrics["runId"]
                try:
                    api_request(
                        base,
                        token,
                        "POST",
                        f"/api/agent/runs/{rid}/answer",
                        {
                            "questionId": obj["questionId"],
                            "selected": [],
                            "custom": "请根据现有信息自行判断并继续完成当前任务，不要等待用户确认。",
                        },
                        timeout=20,
                    )
                    log(f"user_question auto-answered: {str(obj.get('question'))[:160]}")
                except Exception as exc:  # noqa: BLE001
                    log(f"user_question answer failed: {exc}")

    req = urllib.request.Request(
        base + "/api/agent/chat/stream",
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Authorization": "Bearer " + token,
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            event = ""
            data_lines: list[str] = []
            for raw in resp:
                line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                if line == "":
                    if event:
                        handle(event, "\n".join(data_lines))
                        if event in ("done", "error"):
                            break
                    event = ""
                    data_lines = []
                    continue
                if line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    event = line[6:].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[5:].lstrip(" "))
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace") if exc.fp else ""
        metrics["error"] = f"HTTP {exc.code}: {raw[:800]}"
    except Exception as exc:  # noqa: BLE001
        metrics["error"] = f"stream exception: {type(exc).__name__}: {exc}"
    metrics["usageHistory"] = build_usage_history(metrics["usageEvents"])
    return metrics


def build_usage_history(usage_events: list[dict]) -> list[dict]:
    """把后端按轮累加的 usage 事件换算成每轮增量，便于分析固定前缀与缓存命中。"""
    history: list[dict] = []
    prev_prompt = 0
    prev_completion = 0
    prev_cache = 0
    for index, event in enumerate(usage_events or [], start=1):
        prompt = max(0, int(event.get("promptTokens") or 0))
        completion = max(0, int(event.get("completionTokens") or 0))
        cache = max(0, int(event.get("cacheReadTokens") or 0))
        prompt_delta = max(0, prompt - prev_prompt)
        completion_delta = max(0, completion - prev_completion)
        cache_delta = max(0, cache - prev_cache)
        if prompt_delta == 0 and completion_delta == 0 and cache_delta == 0:
            continue
        history.append(
            {
                "round": int(event.get("round") or index),
                "promptTokens": prompt_delta,
                "completionTokens": completion_delta,
                "cacheReadTokens": cache_delta,
                "totalTokens": prompt_delta + completion_delta,
            }
        )
        prev_prompt = max(prev_prompt, prompt)
        prev_completion = max(prev_completion, completion)
        prev_cache = max(prev_cache, cache)
    return history


def total_cache_read_tokens(usage_events: list[dict]) -> int | None:
    """provider 未上报 cacheReadTokens 字段时返回 None，避免把未上报误报成 0 命中。"""
    events = usage_events or []
    if not any("cacheReadTokens" in (event or {}) for event in events):
        return None
    return max((int(event.get("cacheReadTokens") or 0) for event in events), default=0)


def plan_completion_rate(plan_steps) -> float | None:
    if not plan_steps:
        return None
    done = sum(
        1 for step in plan_steps if str(step.get("status", "")).lower() == "completed"
    )
    return round(done / len(plan_steps), 4)


def run_live_task(
    task: dict,
    defaults: dict,
    options: argparse.Namespace,
    run_id: str,
    token: str,
) -> dict:
    tid = task["id"]
    ignore = defaults["ignore"]
    workspace = WORK_ROOT / run_id / tid
    if workspace.exists():
        shutil.rmtree(workspace, ignore_errors=True)
    workspace.parent.mkdir(parents=True, exist_ok=True)
    copy_tree(BENCH_DIR / "fixtures" / tid, workspace)
    initial_snap = snapshot(workspace, ignore)

    base = options.base_url or defaults.get("baseUrl", "http://localhost:8080")
    model = options.model or defaults.get("model")
    provider = options.provider or defaults.get("provider")
    reasoning = options.reasoning_effort or defaults.get("reasoningEffort", "AUTO")
    permission = options.permission or defaults.get("permission", "AUTO")
    timeout = int(options.timeout or defaults.get("requestTimeoutSeconds", 900))

    result: dict = {
        "id": tid,
        "category": task["category"],
        "language": task["language"],
        "smoke": bool(task.get("smoke")),
        "passed": False,
        "verifyPassed": False,
        "protectedViolations": [],
        "unexpectedChanges": [],
        "changedFiles": [],
        "missingExpectations": [],
        "completionStatus": None,
        "completionReason": None,
        "completionMessage": None,
        "productFilesChanged": [],
        "lastVerifyStatus": None,
        "verifyAttempts": 0,
        "statusConsistent": False,
        "rounds": 0,
        "modelCalls": 0,
        "toolCalls": 0,
        "toolFailures": 0,
        "failedTools": [],
        "promptTokens": 0,
        "completionTokens": 0,
        "totalTokens": 0,
        "cacheReadTokens": None,
        "cacheHitRate": None,
        "usageHistory": [],
        "elapsedMs": 0,
        "wallMs": 0,
        "planCompletionRate": None,
        "planEvents": 0,
        "compactions": 0,
        "l3Compactions": 0,
        "compactionDetails": [],
        "approvals": 0,
        "userQuestions": 0,
        "events": {},
        "tools": {},
        "verifyCommands": [],
        "sessionId": None,
        "agentRunId": None,
        "projectId": None,
        "workspace": str(workspace),
        "error": None,
    }

    project_id = None
    project_name = f"coding-bench-{tid}-{run_id}"[:120]
    started = time.time()
    print(f"\n[live][{tid}] 开始（{task['category']} / {task['language']}）", flush=True)
    try:
        _, raw = api_request(
            base,
            token,
            "POST",
            "/api/projects",
            {"name": project_name, "description": "coding-bench 自动评测临时项目"},
        )
        project_id = int(json.loads(raw)["data"]["id"])
        result["projectId"] = project_id
        api_request(
            base,
            token,
            "POST",
            f"/api/projects/{project_id}/workspace/set-path",
            {"path": str(workspace.resolve())},
        )

        payload = {
            "prompt": task["prompt"],
            "projectId": project_id,
            "useRag": False,
            "attachmentIds": [],
            "permission": permission,
            "model": model,
            "provider": provider,
            "reasoningEffort": reasoning,
            "clientRequestId": f"coding-bench-{tid}-{run_id}-{project_id}",
        }
        metrics = stream_chat(base, token, payload, timeout, tid)
        usage = metrics["lastUsage"] or {}
        prompt_tokens = int(usage.get("promptTokens") or 0)
        cache_read_tokens = total_cache_read_tokens(metrics["usageEvents"])
        cache_hit_rate = (
            round(cache_read_tokens / prompt_tokens, 4)
            if cache_read_tokens is not None and prompt_tokens > 0
            else None
        )
        completion = metrics["completion"] or {}
        last_plan = metrics["lastPlan"]
        result.update(
            {
                "sessionId": metrics["sessionId"],
                "agentRunId": metrics["runId"],
                "completionStatus": completion.get("status"),
                "completionReason": completion.get("reason"),
                "completionMessage": completion.get("message"),
                "productFilesChanged": completion.get("filesChanged") or [],
                "rounds": int(usage.get("round") or 0),
                "modelCalls": int(usage.get("round") or 0),
                "toolCalls": metrics["toolCalls"],
                "toolFailures": metrics["toolFailures"],
                "failedTools": metrics["failedTools"],
                "promptTokens": prompt_tokens,
                "completionTokens": int(usage.get("completionTokens") or 0),
                "totalTokens": int(usage.get("totalTokens") or 0),
                "cacheReadTokens": cache_read_tokens,
                "cacheHitRate": cache_hit_rate,
                "usageHistory": metrics["usageHistory"],
                "elapsedMs": int(usage.get("elapsedMs") or 0),
                "planCompletionRate": plan_completion_rate(last_plan),
                "planEvents": metrics["planEvents"],
                "compactions": len(metrics["compactions"]),
                "l3Compactions": sum(
                    1
                    for c in metrics["compactions"]
                    if "L3" in str(c.get("levels") or "")
                ),
                "compactionDetails": metrics["compactions"],
                "approvals": metrics["approvals"],
                "userQuestions": metrics["userQuestions"],
                "events": dict(metrics["events"]),
                "tools": dict(metrics["tools"]),
                "error": metrics["error"],
            }
        )
        if metrics["verifyEvents"]:
            last_verify = metrics["verifyEvents"][-1]
            result["lastVerifyStatus"] = last_verify.get("status")
            result["verifyAttempts"] = len(metrics["verifyEvents"])

        verify_results = run_commands(workspace, task["verify"])
        outcome = evaluate_outcome(workspace, task, initial_snap, ignore, verify_results)
        result.update(
            {
                "passed": outcome["passed"],
                "verifyPassed": outcome["verifyPassed"],
                "protectedViolations": outcome["protectedViolations"],
                "unexpectedChanges": outcome["unexpectedChanges"],
                "changedFiles": outcome["changedFiles"],
                "missingExpectations": outcome["missingExpectations"],
                "verifyCommands": verify_results,
                "statusConsistent": (result["completionStatus"] == "COMPLETED")
                == outcome["verifyPassed"],
            }
        )
        reasons = failure_reasons(outcome, verify_results)
        if result["error"]:
            reasons.insert(0, f"stream/error: {result['error']}")
        result["failureReasons"] = reasons
    except Exception as exc:  # noqa: BLE001
        result["error"] = f"{type(exc).__name__}: {exc}"
        result["failureReasons"] = [result["error"]]
    finally:
        result["wallMs"] = int((time.time() - started) * 1000)
        if project_id is not None:
            try:
                api_request(base, token, "DELETE", f"/api/projects/{project_id}")
            except Exception as exc:  # noqa: BLE001
                result["cleanupWarning"] = f"删除临时项目失败: {exc}"
        if not options.keep_workspaces:
            shutil.rmtree(workspace, ignore_errors=True)

    print(
        f"[live][{tid}] {'PASS' if result['passed'] else 'FAIL'} "
        f"status={result['completionStatus']} verifyPassed={result['verifyPassed']} "
        f"rounds={result['rounds']} tools={result['toolCalls']} "
        f"tokens={result['totalTokens']} wallMs={result['wallMs']}",
        flush=True,
    )
    if not result["passed"]:
        for reason in result.get("failureReasons", []):
            print(f"[live][{tid}]   - {reason}", flush=True)
    return result


def summarize_tasks(tasks: list[dict]) -> dict:
    total = len(tasks)
    passed = sum(1 for t in tasks if t["passed"])
    verify_ok = sum(1 for t in tasks if t["verifyPassed"])
    consistent = sum(1 for t in tasks if t["statusConsistent"])

    def rate(count: int) -> float:
        return round(count / total, 4) if total else 0.0

    tokens = [int(t.get("totalTokens") or 0) for t in tasks]
    walls = [int(t.get("wallMs") or 0) for t in tasks]
    rounds = [int(t.get("rounds") or 0) for t in tasks]
    tools = [int(t.get("toolCalls") or 0) for t in tasks]
    cache_tasks = [t for t in tasks if t.get("cacheReadTokens") is not None]
    total_cache_read = (
        sum(int(t.get("cacheReadTokens") or 0) for t in cache_tasks)
        if cache_tasks
        else None
    )
    cache_prompt_tokens = sum(int(t.get("promptTokens") or 0) for t in cache_tasks)
    cache_hit_rate = (
        round(total_cache_read / cache_prompt_tokens, 4)
        if total_cache_read is not None and cache_prompt_tokens > 0
        else None
    )

    def group(field: str) -> dict:
        groups: dict[str, dict] = {}
        for t in tasks:
            key = str(t.get(field))
            entry = groups.setdefault(key, {"total": 0, "passed": 0})
            entry["total"] += 1
            if t["passed"]:
                entry["passed"] += 1
        return groups

    return {
        "total": total,
        "passed": passed,
        "passRate": rate(passed),
        "verifyPassed": verify_ok,
        "verifyPassRate": rate(verify_ok),
        "statusConsistent": consistent,
        "statusConsistencyRate": rate(consistent),
        "protectedViolations": sum(len(t.get("protectedViolations") or []) for t in tasks),
        "unexpectedChanges": sum(len(t.get("unexpectedChanges") or []) for t in tasks),
        "toolFailures": sum(int(t.get("toolFailures") or 0) for t in tasks),
        "totalTokens": sum(tokens),
        "medianTokens": int(statistics.median(tokens)) if tokens else 0,
        "totalPromptTokens": sum(int(t.get("promptTokens") or 0) for t in tasks),
        "totalCompletionTokens": sum(int(t.get("completionTokens") or 0) for t in tasks),
        "cacheReportedTasks": len(cache_tasks),
        "totalCacheReadTokens": total_cache_read,
        "cacheHitRate": cache_hit_rate,
        "totalWallMs": sum(walls),
        "medianWallMs": int(statistics.median(walls)) if walls else 0,
        "avgRounds": round(sum(rounds) / total, 2) if total else 0,
        "avgToolCalls": round(sum(tools) / total, 2) if total else 0,
        "byLanguage": group("language"),
        "byCategory": group("category"),
    }


def compare_to_baseline(report: dict, baseline: dict) -> dict:
    thresholds = baseline.get("thresholds") or {}
    token_pct = float(thresholds.get("tokenIncreasePct", 25.0))
    elapsed_pct = float(thresholds.get("elapsedIncreasePct", 50.0))
    current_tasks = {t["id"]: t for t in report["tasks"]}
    base_tasks = baseline.get("tasks") or {}
    common = [tid for tid in current_tasks if tid in base_tasks]
    new_tasks = [tid for tid in current_tasks if tid not in base_tasks]
    regressions: list[str] = []
    warnings: list[str] = []

    for tid in common:
        base = base_tasks[tid]
        cur = current_tasks[tid]
        if base.get("passed") and not cur.get("passed"):
            reasons = "; ".join(cur.get("failureReasons") or []) or "验收未通过"
            regressions.append(f"{tid}: 基线通过，本次失败（{reasons}）")
    for tid in new_tasks:
        if not current_tasks[tid].get("passed"):
            regressions.append(f"{tid}: 新增任务不在基线中且本次失败")

    comparable = [
        tid
        for tid in common
        if base_tasks[tid].get("passed") and current_tasks[tid].get("passed")
    ]
    base_tokens = sum(int(base_tasks[t].get("totalTokens") or 0) for t in comparable)
    cur_tokens = sum(int(current_tasks[t].get("totalTokens") or 0) for t in comparable)
    base_elapsed = sum(int(base_tasks[t].get("elapsedMs") or 0) for t in comparable)
    cur_elapsed = sum(int(current_tasks[t].get("elapsedMs") or 0) for t in comparable)
    if comparable and base_tokens > 0:
        if cur_tokens > base_tokens * (1 + token_pct / 100.0):
            warnings.append(
                f"可比任务 token 增长超过阈值 {token_pct}%: "
                f"{base_tokens} -> {cur_tokens}"
            )
    if comparable and base_elapsed > 0:
        if cur_elapsed > base_elapsed * (1 + elapsed_pct / 100.0):
            warnings.append(
                f"可比任务模型耗时增长超过阈值 {elapsed_pct}%: "
                f"{base_elapsed}ms -> {cur_elapsed}ms"
            )

    return {
        "available": True,
        "baselineUpdatedAt": baseline.get("updatedAt"),
        "commonTasks": common,
        "newTasks": new_tasks,
        "skippedBaselineTasks": sorted(set(base_tasks) - set(current_tasks)),
        "regressions": regressions,
        "warnings": warnings,
        "gatePassed": not regressions,
        "thresholds": {
            "tokenIncreasePct": token_pct,
            "elapsedIncreasePct": elapsed_pct,
        },
        "comparableTasks": comparable,
        "baselineTokens": base_tokens,
        "currentTokens": cur_tokens,
        "baselineElapsedMs": base_elapsed,
        "currentElapsedMs": cur_elapsed,
    }


def baseline_payload(report: dict) -> dict:
    keep_keys = [
        "passed",
        "verifyPassed",
        "completionStatus",
        "statusConsistent",
        "rounds",
        "modelCalls",
        "toolCalls",
        "toolFailures",
        "promptTokens",
        "completionTokens",
        "totalTokens",
        "elapsedMs",
        "wallMs",
        "planCompletionRate",
        "compactions",
        "l3Compactions",
        "approvals",
        "category",
        "language",
        "smoke",
    ]
    return {
        "version": 1,
        "updatedAt": report["timestamp"],
        "runId": report["runId"],
        "mode": report["mode"],
        "model": report["model"],
        "provider": report["provider"],
        "thresholds": {
            "passRateDropPp": 0.0,
            "tokenIncreasePct": 25.0,
            "elapsedIncreasePct": 50.0,
        },
        "summary": report["summary"],
        "tasks": {
            t["id"]: {key: t.get(key) for key in keep_keys} for t in report["tasks"]
        },
    }


def write_report(report: dict, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def print_summary(report: dict) -> None:
    summary = report["summary"]
    print("\n=== coding-bench summary ===")
    print(
        f"mode={report['mode']} model={report['model']} provider={report['provider']} "
        f"tasks={summary['total']} passed={summary['passed']} "
        f"passRate={summary['passRate']}"
    )
    print(
        f"verifyPassRate={summary['verifyPassRate']} "
        f"statusConsistencyRate={summary['statusConsistencyRate']} "
        f"protectedViolations={summary['protectedViolations']} "
        f"unexpectedChanges={summary['unexpectedChanges']}"
    )
    print(
        f"tokens={summary['totalTokens']} (median={summary['medianTokens']}) "
        f"wall={summary['totalWallMs']}ms (median={summary['medianWallMs']}ms) "
        f"avgRounds={summary['avgRounds']} avgToolCalls={summary['avgToolCalls']}"
    )
    if summary.get("cacheHitRate") is not None:
        print(
            f"cacheRead={summary['totalCacheReadTokens']} "
            f"cacheHitRate={summary['cacheHitRate']} "
            f"cacheReportedTasks={summary['cacheReportedTasks']}"
        )
    else:
        print("cacheRead=n/a (provider usage did not report cacheReadTokens)")
    for task in report["tasks"]:
        print(
            f"  - {task['id']}: {'PASS' if task['passed'] else 'FAIL'} "
            f"verify={task['verifyPassed']} status={task['completionStatus']} "
            f"rounds={task['rounds']} tools={task['toolCalls']} "
            f"tokens={task['totalTokens']} wallMs={task['wallMs']}"
        )
        if not task["passed"]:
            for reason in task.get("failureReasons") or []:
                print(f"      · {reason}")
    comparison = report.get("baseline")
    if comparison and comparison.get("available"):
        print(
            f"baseline gate: {'PASS' if comparison['gatePassed'] else 'FAIL'} "
            f"common={len(comparison['commonTasks'])} "
            f"regressions={len(comparison['regressions'])} "
            f"warnings={len(comparison['warnings'])}"
        )
        for item in comparison["regressions"]:
            print(f"  ! regression: {item}")
        for item in comparison["warnings"]:
            print(f"  ~ warning: {item}")


def command_live(args) -> int:
    manifest = load_manifest()
    defaults = manifest["defaults"]
    tasks = select_tasks(manifest, args)
    if not tasks:
        raise SystemExit("没有匹配的任务")
    if args.update_baseline and len(tasks) != len(manifest["tasks"]):
        raise SystemExit("--update-baseline 只允许在全量任务上执行，不能只跑子集")

    token_file = Path(args.token_file or defaults["tokenFile"])
    if not token_file.is_absolute():
        token_file = ROOT / token_file
    if not token_file.is_file():
        print(f"[live] 令牌文件不存在: {token_file}", file=sys.stderr)
        return 2
    token = token_file.read_text(encoding="utf-8").strip()
    base = args.base_url or defaults.get("baseUrl", "http://localhost:8080")
    healthy, detail = check_health(base)
    if not healthy:
        print(f"[live] 后端不可用（{base}/actuator/health）: {detail}", file=sys.stderr)
        return 2

    if args.task:
        mode = "custom"
    elif args.smoke:
        mode = "smoke"
    else:
        mode = "full"
    run_id = datetime.now().strftime("%Y%m%d-%H%M%S")
    model = args.model or defaults.get("model")
    provider = args.provider or defaults.get("provider")

    results = []
    for task in tasks:
        results.append(run_live_task(task, defaults, args, run_id, token))

    summary = summarize_tasks(results)
    report = {
        "version": 1,
        "timestamp": datetime.now().isoformat(timespec="seconds"),
        "runId": run_id,
        "mode": mode,
        "baseUrl": base,
        "model": model,
        "provider": provider,
        "permission": args.permission or defaults.get("permission", "AUTO"),
        "reasoningEffort": args.reasoning_effort
        or defaults.get("reasoningEffort", "AUTO"),
        "tasks": results,
        "summary": summary,
        "baseline": None,
    }

    gate_passed = all(t["passed"] for t in results)
    if args.update_baseline:
        failed = [t["id"] for t in results if not t["passed"]]
        if failed:
            report["baseline"] = {
                "available": False,
                "gatePassed": False,
                "reason": "存在未通过任务，拒绝更新基线: " + ", ".join(failed),
            }
            gate_passed = False
        else:
            baseline = baseline_payload(report)
            BASELINE_PATH.parent.mkdir(parents=True, exist_ok=True)
            BASELINE_PATH.write_text(
                json.dumps(baseline, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            report["baseline"] = {
                "available": False,
                "gatePassed": True,
                "updated": str(BASELINE_PATH.relative_to(ROOT).as_posix()),
            }
    else:
        baseline_path = Path(args.baseline) if args.baseline else BASELINE_PATH
        if not baseline_path.is_absolute():
            baseline_path = ROOT / baseline_path
        if baseline_path.is_file():
            baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
            comparison = compare_to_baseline(report, baseline)
            report["baseline"] = comparison
            gate_passed = comparison["gatePassed"]
        else:
            report["baseline"] = {
                "available": False,
                "gatePassed": gate_passed,
                "reason": f"基线不存在: {baseline_path}",
            }

    report_path = (
        Path(args.report)
        if args.report
        else REPORTS_DIR / f"coding-bench-{run_id}.json"
    )
    if not report_path.is_absolute():
        report_path = ROOT / report_path
    write_report(report, report_path)
    print_summary(report)
    print(f"\n[live] 报告已写入: {report_path}")
    if args.keep_workspaces:
        print(f"[live] 工作区保留在: {WORK_ROOT / run_id}")
    return 0 if gate_passed else 1


# ----------------------------------------------------------------------
# CLI
# ----------------------------------------------------------------------

def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="金月 coding benchmark 运行器")
    sub = parser.add_subparsers(dest="mode_cmd", required=True)

    gate = sub.add_parser("gate", help="离线校验夹具与 gold overlay")
    gate.add_argument("--task", action="append", help="只校验指定任务，可重复或逗号分隔")
    gate.add_argument("--smoke", action="store_true", help="只校验 smoke 任务")

    live = sub.add_parser("live", help="真实模型端到端运行")
    live.add_argument("--task", action="append", help="只跑指定任务，可重复或逗号分隔")
    live.add_argument("--smoke", action="store_true", help="只跑 smoke 子集")
    live.add_argument(
        "--update-baseline",
        action="store_true",
        help="全量任务全部通过后写入 baseline.json",
    )
    live.add_argument("--baseline", help="指定对比基线路径（默认 eval/coding-bench/baseline.json）")
    live.add_argument("--report", help="指定报告输出路径")
    live.add_argument("--keep-workspaces", action="store_true", help="保留任务工作区便于排查")
    live.add_argument("--base-url", help="后端地址，默认取 manifest defaults.baseUrl")
    live.add_argument("--token-file", help="本地令牌文件，默认取 manifest defaults.tokenFile")
    live.add_argument("--model", help="覆盖模型")
    live.add_argument("--provider", help="覆盖 provider")
    live.add_argument("--permission", help="覆盖工作权限（默认 AUTO）")
    live.add_argument("--reasoning-effort", help="覆盖 reasoningEffort")
    live.add_argument("--timeout", type=int, help="单任务 SSE 超时秒数")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.mode_cmd == "gate":
        return command_gate(args)
    if args.mode_cmd == "live":
        return command_live(args)
    parser.error("未知命令")
    return 2


if __name__ == "__main__":
    sys.exit(main())
