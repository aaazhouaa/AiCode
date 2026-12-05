#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
AiCode 后台任务监控面板脚本

功能：
1. 优先读取 App 注入的 AICODE_BACKGROUND_TASKS，展示正在运行的后台任务
   （构建、测试、编译、后台服务等）的任务名、命令与已运行时长；
2. 环境变量不可用时回退到容器内进程扫描，覆盖历史版本与 App 重启后的场景；
3. 智能过滤容器宿主包装、空闲 Shell、守护进程及 MCP 系统服务噪声；
4. 支持多任务并行展示，无后台任务时自动切回模型状态与 Token 消耗面板；
5. 内置一键「刷新」按钮，随时更新后台进度。
"""

import os
import json
import stat
import subprocess
import re

# 需要排除的纯系统级/守护类进程关键词（避免把系统自身当成后台任务）
SYSTEM_IGNORE_PATTERNS = [
    "libproot.so",
    "dashboard_task_monitor",
    "demo_tasks.py",
    "playwright/mcp",
    "playwright-mcp",
    "@modelcontextprotocol",
    "sshd",
    "dropbear",
    # MCP 拉起的浏览器自动化进程族。crashpad_handler 会自我 daemon 化（ppid 变 1），
    # 断掉父子关系无法回溯，只能按名字兜底。
    "/opt/chrome/",
    "chrome-linux",
    "chrome_crashpad",
]

# 常驻守护进程：它们在首次任务后一直存活，不随任务结束而退出，
# 若当成「后台任务」会永久占着面板（Gradle daemon、语言服务器等）。
# 与 SYSTEM_IGNORE_PATTERNS 的区别：这些只在「守护进程判定」里生效（见 is_daemon_process），
# 不能按名字无差别过滤——否则用户真跑 `./gradlew ...` 的构建也会被误伤。
DAEMON_PATTERNS = [
    r"org\.gradle\.launcher\.daemon\.bootstrap\.GradleDaemon",
    r"gradle-daemon-main",
    # Kotlin 编译守护进程：Gradle 编译 Kotlin 时由客户端拉起，构建结束后不退出
    # （命令行带 -Dkotlin.environment.keepalive，且 --daemon-autoshutdownIdleSeconds=7200，
    # 即空闲 2 小时才自动关闭）。其命令行含一大串 /root/.gradle/caches/... 路径，
    # 会被 TASK_LABELS 的 `\bgradle\b` 匹配成「Android 构建」，于是构建完成后
    # 面板长期挂着一个并不存在的构建任务。这里按守护进程主类名整体排除。
    r"org\.jetbrains\.kotlin\.daemon\.KotlinCompileDaemon",
    # AAPT2 守护模式：由 Gradle 拉起后常驻，构建结束仍活着。
    r"aapt2\s+m\b",
]

# MCP 服务启动器特征：启动器本身已被 SYSTEM_IGNORE_PATTERNS 排除，
# 但它拉起的整棵子进程树（如 Chrome 的 zygote / gpu / renderer）也是基础设施，需一并排除。
MCP_LAUNCHER_PATTERNS = [
    "playwright/mcp",
    "playwright-mcp",
    "@modelcontextprotocol",
]

# 纯空闲的交互式 Shell 命令（排队等待键盘输入的 Shell 不算后台任务）
IDLE_SHELL_PATTERNS = [
    r"^/bin/(ba|z|a)?sh$",
    r"^/bin/sh\s+-c\s+exec\s+.*shell$",
    r"^sh$",
    r"^bash$",
    r"^zsh$",
]

# 把命令行识别成人类可读的任务名。顺序尤为重要：先匹配「动作」再匹配工具名，
# 否则 `pip install pytest` 会被里面的 pytest 误判成「测试」、
# `git clone .../vite-app` 会被仓库名里的 vite 误判成「前端构建」。
TASK_LABELS = [
    (re.compile(r"assemble\w*|bundle\w*|gradlew|\bgradle\b", re.I), "Android 构建"),
    # 包安装类：动作是「装东西」，先于工具名匹配
    (re.compile(r"\bpip3?\s+install\b|\bpoetry\b|\bconda\b|\buv\s+pip\b", re.I), "Python 安装"),
    (re.compile(r"\b(npm|pnpm|yarn)\s+(install|add|ci)\b", re.I), "Node 安装"),
    # 传输类：命令行里常带仓库名/文件名，也需先于工具名匹配
    (re.compile(r"\bgit\s+(clone|fetch|pull|push)\b", re.I), "Git 同步"),
    (re.compile(r"\bcurl\b|\bwget\b", re.I), "下载"),
    (re.compile(r"\bffmpeg\b", re.I), "媒体处理"),
    # 编译 / 测试
    (re.compile(r"\bcargo\s+(build|test|run)\b|\brustc\b", re.I), "Rust 编译"),
    (re.compile(r"\bmake\b|\bcmake\b|\bninja\b", re.I), "源码编译"),
    (re.compile(r"\bpytest\b|\bjest\b|\bvitest\b|go\s+test|unittest", re.I), "测试"),
    (re.compile(r"\bvite\b|\bwebpack\b|\besbuild\b", re.I), "前端构建"),
    (re.compile(r"\bnpm\s+run\b|\byarn\s+run\b|\bpnpm\s+run\b", re.I), "Node 任务"),
    # 兜底：解释器
    (re.compile(r"\bpython3?\b", re.I), "Python 脚本"),
    (re.compile(r"\bnode\b|\bnpx\b", re.I), "Node 脚本"),
    (re.compile(r"\bjava\b|\bkotlin\b", re.I), "JVM 任务"),
]

CLK_TCK = os.sysconf("SC_CLK_TCK")

# 纯辅助命令：面板调用链（如 `bash -c "cd ... && python3 panel | grep ..."`）会留下
# 这类短命进程，它们不是用户的后台任务，且大多瞬间就消失。按其首个词过滤。
#
# 只放「基本不可能是长任务」的流处理/探针命令。像 sleep / tail / find / cp / mv / rm /
# du / chmod 这类既能当调用链配角、又常被用户当真实后台任务跑的命令不能进这个集合：
# 否则 `sleep 1 && ./build.sh`、`tail -f app.log`、`find / -name x` 会被当残留而永不显示。
# 它们若真是调用链残留，也多为瞬间消失，或已被祖先进程（collect_ancestor_pids）与
# 管道同伴（collect_pipeline_peer_pids）排除。
HELPER_COMMANDS = {
    "cd", "echo", "printf", "export", "set", "source", ".", "read", "test", "[",
    "grep", "egrep", "fgrep", "head", "cat", "cut", "sed", "awk", "wc",
    "sort", "uniq", "tr", "xargs", "tee", "which", "command", "type",
    "dirname", "basename", "readlink", "realpath", "env", "nohup", "setsid",
    "disown", "wait", "kill", "pkill", "pgrep", "true", "false",
    "ps", "top", "df", "date", "hostname", "id", "uname", "boot",
}

# 光杆解释器/壳（无参数），说明它不是“在执行某个任务”，而是等输入的容器
BARE_INTERPRETERS = {"sh", "bash", "zsh", "ash", "dash", "python", "python3", "node", "java", "npm", "npx"}


def _first_token(cmd: str) -> str:
    parts = cmd.split()
    return parts[0] if parts else ""


def is_helper_invocation(real_cmd: str) -> bool:
    """是否为调用链遗留的辅助/短命命令（不属于用户的后台任务）。"""
    head = _first_token(real_cmd)
    if not head:
        return True
    # 取命令名（去路径），如 /usr/bin/head -> head
    name = os.path.basename(head)
    if name in HELPER_COMMANDS:
        return True
    # 光杆解释器（无后续参数）不算任务
    if name in BARE_INTERPRETERS and len(real_cmd.split()) == 1:
        return True
    return False


def _read_proc_stat(pid: str):
    """读 /proc/<pid>/stat 的 state/utime/stime/starttime（单位：clock tick）。

    starttime 是「开机至今」的 tick 数。PRoot 下 /proc/uptime 与 /proc/stat 都不可读，
    无法把它换算成墙钟时刻；但同一开机周期内两个进程的 starttime 相减（见 elapsed_from_start）
    得到的就是二者启动时间差，这个差值不依赖 uptime。
    """
    try:
        with open(f"/proc/{pid}/stat") as f:
            data = f.read()
    except OSError:
        return None
    # comm 字段可能含空格与括号，从最后一个 ')' 之后切分才安全
    fields = data.rsplit(")", 1)[1].split()
    try:
        return {
            # 字段含义：state 是第 1 个，utime/stime 是第 12/13 个，starttime 是第 20 个
            "state": fields[0],
            "utime": int(fields[11]),
            "stime": int(fields[12]),
            "starttime": int(fields[19]),
        }
    except (IndexError, ValueError):
        return None


def elapsed_from_start(target_start_ticks, self_start_ticks) -> float:
    """用「自身 starttime - 目标 starttime」算目标进程已运行秒数。

    不能用 /proc/<pid> 目录 mtime：实测它会随进程活动跳变（同一 PID 两次读到差 1 小时），不是启动时刻。
    starttime 则是内核固定的开机 tick 计数，两者相减即启动时间差，无需 uptime（本容器不可读）。
    [self_start_ticks] 由调用方读一次后传进来，避开逐个任务重读 /proc/self/stat。
    """
    if self_start_ticks is None or target_start_ticks is None:
        return None
    # 目标比脚本自身还晚启动时差值为负（如与脚本同时拉起）——按刚启动处理
    delta_ticks = max(0, self_start_ticks - target_start_ticks)
    return delta_ticks / CLK_TCK


def _as_int(value, default: int = 0) -> int:
    """安全地把环境变量转成整数。

    Token 计数由 App 注入，正常是纯数字；但空串或异常值（未注入、被截断等）
    会让裸 int() 抛 ValueError 并导致脚本整个不出图，这里统一兜底。
    """
    try:
        return int(str(value).strip())
    except (ValueError, TypeError):
        return default


def format_duration(seconds) -> str:
    """把秒数写成中文时长（3秒 / 5分12秒 / 1时03分）。"""
    try:
        s = int(max(0, float(seconds)))
    except (TypeError, ValueError):
        return "未知"
    if s < 60:
        return f"{s}秒"
    if s < 3600:
        return f"{s // 60}分{s % 60:02d}秒"
    return f"{s // 3600}时{(s % 3600) // 60:02d}分"


def describe_task(real_cmd: str) -> str:
    """按命令行特征识别出人类可读的任务名，识别不出来时回退到程序名。"""
    for pattern, label in TASK_LABELS:
        if pattern.search(real_cmd):
            return label
    head = real_cmd.split()[0] if real_cmd.split() else real_cmd
    return os.path.basename(head) or "未知任务"


def metric_column(label: str, value: str) -> dict:
    """一个「小标签在上、加粗数值在下」的指标列（面板里成组复用）。

    列宽用等分权重（"1"）而非自适应：同一个列里上下两组指标共用一套
    列边界，标签才能上下对齐成一张表。
    """
    return {
        "type": "Column",
        "width": "1",
        "gap": 1,
        "items": [
            {"type": "TextBlock", "text": label, "size": "Small", "isSubtle": True},
            {"type": "TextBlock", "text": value, "size": "Small", "weight": "Bolder"},
        ],
    }


def metric_group(columns: list, gap: int = 12) -> dict:
    """一行由若干指标列组成的 ColumnSet。"""
    return {"type": "ColumnSet", "gap": gap, "columns": columns}


def format_tokens(token_val) -> str:
    """将 Token 数值转换为人类易读的格式：

    - >= 999,950 时转为 M（保留 2 位小数去尾零，如 1M、1.25M、115.37M）
    - >= 1,000 时转为 k（保留 1 位小数，如 28.5k、999.9k）
    - < 1,000 时若大于 0 显示为 0.xk，若为 0 显示 0k

    切 M 的阈值取 999,950 而非 1,000,000：k 格式保留 1 位小数，999,950 起
    会舍入成「1000.0k」，与「1M」表示同一量级却显示不同，故提前切到 M。
    """
    try:
        val = float(token_val)
        if val >= 999_950:
            m_val = val / 1_000_000.0
            return f"{m_val:.2f}".rstrip("0").rstrip(".") + "M"
        k_val = val / 1000.0
        if k_val == 0:
            return "0k"
        formatted = f"{k_val:.1f}".rstrip("0").rstrip(".")
        return f"{formatted}k"
    except (ValueError, TypeError):
        return "0k"


def format_price(token_val) -> str:
    """把「美元/百万 Token」单价格式化成人读形式（如 $0.256、$1.28、$0.0128）。

    单价数量级跨度很大（缓存读取常是输入的十分之一），按量级选小数位，
    去掉尾随零但不误删整数位（"100" 不能变成 "1"）。
    """
    try:
        val = float(token_val)
    except (TypeError, ValueError):
        return "$0"
    if val <= 0:
        return "$0"
    if val >= 100:
        text = f"{val:.4g}"
    elif val >= 1:
        text = f"{val:.2f}"
    elif val >= 0.01:
        text = f"{val:.3f}"
    else:
        text = f"{val:.4f}"
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    return "$" + text


def extract_real_command(cmd_line: str) -> str:
    """从 AiCode 终端或 sh -c 的包装中提取真实执行的用户命令。"""
    cmd = cmd_line.strip()

    # 1. 匹配 AiCode terminal 工具启动的命令模式：
    # cd ~/workspace ...; export ENV=/etc/profile; <真实命令>; ec=$?; echo "[command exited: ...]"
    m = re.search(r"export ENV=/etc/profile;\s*(.*?);\s*ec=\$?", cmd)
    if m:
        return m.group(1).strip()

    # 2. 匹配通用的 sh -c "..." 包装
    m2 = re.match(r"^(?:/bin/)?(?:ba|z)?sh\s+-c\s+[\"']?(.*?)[\"']?$", cmd)
    if m2:
        inner = m2.group(1).strip()
        # 排除内部只是 ps / grep 等探针命令
        if not any(inner.startswith(prefix) for prefix in ["ps ", "pgrep ", "head ", "which "]):
            return inner

    return cmd


def is_system_noise(cmd: str, pid: str, current_pid: int) -> bool:
    """判断是否为需要过滤的系统噪音或空闲 Shell。"""
    cmd = cmd.strip()
    # 忽略面板脚本自身
    if str(current_pid) == pid:
        return True
    # 忽略面板脚本自身的其它实例（同一脚本可能被 App 并发拉起多次）
    if "dashboard_task_monitor" in cmd or "demo_tasks.py" in cmd:
        return True

    # 方括号包裹的进程名（如 [ps]、[sleep]、[kworker/0:1]）：
    # 内核线程，或 PRoot + hidepid 下读不到 cmdline 的进程，ps 回退显示 comm 并加方括号。
    # 注意先 strip：ps 在 hidepid 下会输出带尾随空格的「comm 」形式，不 strip 会漏过。
    if cmd.startswith("[") and cmd.endswith("]"):
        return True

    # 忽略基础系统关键字
    for pattern in SYSTEM_IGNORE_PATTERNS:
        if pattern in cmd:
            return True

    # 忽略仅用作探针的 ps / grep 等命令
    if cmd.startswith("ps -") or cmd.startswith("head ") or "ps -eo" in cmd:
        return True

    # 忽略纯空闲的交互 Shell
    for pat in IDLE_SHELL_PATTERNS:
        if re.match(pat, cmd.strip()):
            return True

    return False


def is_daemon_process(cmd: str) -> bool:
    """是否为常驻守护进程（基础设施，不是用户正在跑的任务）。

    Gradle daemon 是最典型的坑：首次构建后它一直活着，命令行里又带着
    `.gradle` 路径与 `GradleDaemon` 类名，无论怎么收紧任务名正则都会被
    认成「Android 构建」，于是面板永久显示一个不存在的构建任务（它甚至
    `--stop` 都停不掉）。

    这里始终排除而不是「只在空闲时排除」：用户跑的永远是 `gradle`/`gradlew`
    客户端，daemon 是它拉起的服务；构建进行中 daemon 会带着编译器子进程，
    若不一并排除，面板会多出一条同名重复项。
    """
    for pattern in DAEMON_PATTERNS:
        if re.search(pattern, cmd):
            return True
    return False


def collect_ancestor_pids(records, start_pid) -> set:
    """向上回溯 [start_pid] 的祖先进程 PID 集。

    面板脚本总是由 App 的命令包装链拉起（bash -c / proot / 调用方脚本）。
    这些祖先进程是启动基础设施，永远不是用户的后台任务，必须整体排除
    —— 逐个按命令名猜（cd/bash/python3…）总会漏。
    """
    parent_of = {r["pid"]: r["ppid"] for r in records}
    ancestors = set()
    cur = str(start_pid)
    for _ in range(len(records) + 1):
        cur = parent_of.get(cur)
        if not cur or cur in ancestors or cur == "0":
            break
        ancestors.add(cur)
    return ancestors


def collect_descendant_pids(records, root_pids) -> set:
    """向下展开 [root_pids] 的全部后代 PID。

    MCP 服务（如 playwright）会拉出一大片子进程（浏览器主进程、zygote、gpu、
    renderer…）。只排启动器本身不够，必须把整棵子树都算作基础设施一起排除。
    """
    children = {}
    for r in records:
        children.setdefault(r["ppid"], []).append(r["pid"])
    result = set()
    stack = list(root_pids)
    while stack:
        parent = stack.pop()
        for child in children.get(parent, []):
            if child not in result:
                result.add(child)
                stack.append(child)
    return result


def collect_pipeline_peer_pids(candidate_pids) -> set:
    """面板自己所在管道的同伴 PID。

    面板常被这样调用：`python3 dashboard_task_monitor.py | python3 -c ...`。
    管道右侧的 reader 与面板是同一条命令行的兄弟进程，会命中「Python 脚本」
    标签，于是面板一边输出卡片、一边把自己调用链的同伴报成后台任务。

    判据用管道本身而非进程名/父进程：面板 stdout 是管道时，把句柄指向同一条
    管道（同一个 pipe inode）的其他进程视为同伴。这样「管道两端都是 `python3`」
    这种同名情况能精确分开，而真实后台任务（stdout 也连着管道，但 inode 不同）
    不会被误伤。

    [candidate_pids] 只传「尚未被其他规则排除、有可能成为任务」的进程：
    读 /proc/*/fd 是逐进程目录遍历，而容器里绝大多数进程（proot 包装、Chrome、
    守护进程…）已在前面被判为噪音，无需再花代价。过滤后要扫的进程通常只剩个位数。

    重定向到文件时 stdout 不是管道，直接返回空集。

    返回值是 PID 字符串：调用方的 pid 来自 `ps` 输出，全是 str，
    这里必须同类型才能被 excluded_pids 的成员判断命中。
    """
    if not candidate_pids:
        return set()
    try:
        st = os.fstat(1)
    except OSError:
        return set()
    if not stat.S_ISFIFO(st.st_mode):
        return set()
    target = f"pipe:[{st.st_ino}]"
    me = str(os.getpid())
    peers = set()
    for entry in candidate_pids:
        if entry == me:
            continue
        fd_dir = f"/proc/{entry}/fd"
        try:
            fds = os.listdir(fd_dir)
        except OSError:
            continue
        for fd in fds:
            try:
                if os.readlink(os.path.join(fd_dir, fd)) == target:
                    peers.add(entry)
                    break
            except OSError:
                continue
    return peers


def load_api_tasks():
    """读取 App 注入的后台任务快照（AICODE_BACKGROUND_TASKS）。

    返回结构与原 ps 扫描结果对齐，额外带 command / kind_label：
    title、command、elapsed_sec、elapsed_text、kind_label。
    环境变量缺失或损坏时返回空列表，由 ps 扫描兜底。
    """
    raw = os.environ.get("AICODE_BACKGROUND_TASKS", "").strip()
    if not raw:
        return []
    try:
        items = json.loads(raw)
    except (ValueError, TypeError):
        return []
    if not isinstance(items, list):
        return []

    kind_labels = {"bash": "Bash", "terminal": "终端"}
    tasks = []
    for item in items:
        if not isinstance(item, dict):
            continue
        title = str(item.get("title") or "").strip() or "后台任务"
        command = str(item.get("command") or "").strip()
        elapsed = item.get("elapsedSec", 0)
        try:
            elapsed = max(0.0, float(elapsed))
        except (ValueError, TypeError):
            elapsed = 0.0
        tasks.append({
            "id": str(item.get("id") or ""),
            "title": title,
            "command": command,
            "kind_label": kind_labels.get(str(item.get("kind") or "").lower(), "任务"),
            "elapsed_sec": elapsed,
            "elapsed_text": format_duration(elapsed),
            "source": "api",
        })
    tasks.sort(key=lambda t: t["elapsed_sec"], reverse=True)
    return tasks


def get_all_background_tasks():
    """扫描并获取当前容器内所有正在运行的真实后台任务。"""
    current_pid = os.getpid()
    tasks = []

    try:
        # 查询所有进程的 PID、父进程 PPID、完整命令行 args
        # （不含 etime：PRoot 下它取不到系统启动时间，值不可用）
        res = subprocess.run(
            ["ps", "-eo", "pid,ppid,args"],
            capture_output=True,
            text=True,
            timeout=3
        )
        if res.returncode != 0:
            return []

        lines = res.stdout.strip().split("\n")
        if len(lines) <= 1:
            return []

        raw_records = []
        for line in lines[1:]:
            parts = line.strip().split(None, 2)
            if len(parts) < 3:
                continue
            pid, ppid, raw_cmd = parts[0], parts[1], parts[2].strip()
            raw_records.append({"pid": pid, "ppid": ppid, "raw_cmd": raw_cmd})

        # 排除自身调度链（含 App 包装 shell 与调用方脚本）
        excluded_pids = collect_ancestor_pids(raw_records, current_pid)

        # 排除 MCP 服务的整棵子进程树（启动器本身由名字规则过滤）
        mcp_root_pids = {
            r["pid"] for r in raw_records
            if any(p in r["raw_cmd"] for p in MCP_LAUNCHER_PATTERNS)
        }
        excluded_pids |= collect_descendant_pids(raw_records, mcp_root_pids)

        # 先做一遍廉价过滤，得出「有可能成为任务」的进程，
        # 供管道同伴判定使用：读 fd 是目录遍历，不必对已排除的噪音进程白花代价。
        candidate_pids = [
            r["pid"] for r in raw_records
            if r["pid"] not in excluded_pids
            and not is_system_noise(r["raw_cmd"], r["pid"], current_pid)
            and not is_daemon_process(r["raw_cmd"])
        ]

        # 排除面板自身所在管道的同伴进程（如 `panel | python3 -c ...` 的 reader）
        excluded_pids |= collect_pipeline_peer_pids(candidate_pids)

        # 自身 starttime 只读一次（每个任务的耗时都要减它，不必重复读文件）
        self_stat = _read_proc_stat("self")
        self_start_ticks = self_stat["starttime"] if self_stat else None

        seen_cmds = set()

        for rec in raw_records:
            pid = rec["pid"]
            raw_cmd = rec["raw_cmd"]

            if pid in excluded_pids:
                continue

            if is_system_noise(raw_cmd, pid, current_pid):
                continue

            # 僵尸进程（已结束、等父进程回收）也是残留，不是任务
            stat_info = _read_proc_stat(pid)
            if stat_info and stat_info["state"] == "Z":
                continue

            # 常驻守护进程（Gradle daemon 等）是基础设施，不是用户任务
            if is_daemon_process(raw_cmd):
                continue

            real_cmd = extract_real_command(raw_cmd)
            if not real_cmd or is_system_noise(real_cmd, pid, current_pid):
                continue
            # 过滤调用链遗留的辅助命令（cd/grep/head…）
            if is_helper_invocation(real_cmd):
                continue

            # 去重：父子进程执行同一命令时，只保留一份
            norm_key = re.sub(r"\s+", " ", real_cmd[:80])
            if norm_key in seen_cmds:
                continue
            seen_cmds.add(norm_key)

            # 任务名：优先按命令特征识别成中文，识别不出则回退程序名
            display_title = describe_task(real_cmd)

            # 真实耗时：靠两进程 starttime 相减（ps etime / 目录 mtime 在 PRoot 下都不可用）
            start_ticks = stat_info["starttime"] if stat_info else None
            elapsed_sec = elapsed_from_start(start_ticks, self_start_ticks)

            tasks.append({
                "id": pid,
                "title": display_title,
                "command": real_cmd,
                "kind_label": "进程",
                "elapsed_sec": elapsed_sec,
                "elapsed_text": format_duration(elapsed_sec) if elapsed_sec is not None else "未知",
                "source": "ps",
            })

        # 按已运行时长降序，让最久的任务排在前面（收起态文案据此取首项）
        tasks.sort(key=lambda t: t["elapsed_sec"] or 0, reverse=True)

    except Exception:
        pass

    return tasks


def task_container(task: dict) -> dict:
    """把单个任务渲染成「标题 + 来源 + 时长 + 命令」的容器块。"""
    items = [
        {
            "type": "Row",
            "items": [
                {"type": "TextBlock", "text": f"**{task['title']}**", "weight": 1},
                {"type": "Badge", "text": task.get("kind_label") or "任务", "style": "Warning"},
                {"type": "TextBlock", "text": task["elapsed_text"], "size": "Small", "weight": "Bolder"},
            ],
        }
    ]
    command = (task.get("command") or "").strip()
    if command:
        items.append({
            "type": "TextBlock",
            "text": command,
            "size": "Small",
            "isSubtle": True,
            "maxLines": 2,
        })
    return {
        "type": "Container",
        "style": "Subtle",
        "cornerRadius": 6,
        "padding": [6, 10],
        "items": items,
    }


def main():
    # 1. 读取环境上下文
    model = os.environ.get("AICODE_MODEL", "AI 助手")
    short_model = model.split("/")[-1] if "/" in model else model
    total_input = os.environ.get("AICODE_TOTAL_INPUT_TOKENS", "0")
    total_output = os.environ.get("AICODE_TOTAL_OUTPUT_TOKENS", "0")
    # 当前生效模型的单价（美元/百万 Token），与 price_probe.py 同一来源
    cost_in = os.environ.get("AICODE_MODEL_INPUT_COST_USD_PER_M", "0")
    cost_out = os.environ.get("AICODE_MODEL_OUTPUT_COST_USD_PER_M", "0")
    cost_cache = os.environ.get("AICODE_MODEL_CACHE_READ_COST_USD_PER_M", "0")

    # 2. 优先消费 App 的任务快照；不可用时回退进程扫描
    tasks = load_api_tasks()
    if not tasks:
        tasks = get_all_background_tasks()

    # 3. 构造 Adaptive Card
    if tasks:
        # ==================== 存在后台任务 ====================
        task_count = len(tasks)
        primary_task = tasks[0]

        # 收起态：任务名 + 真实已运行时长
        if task_count == 1:
            compact_text = f"**{primary_task['title']}**（已运行 {primary_task['elapsed_text']}）"
        else:
            compact_text = f"**{primary_task['title']}** 等 {task_count} 个任务（最长 {primary_task['elapsed_text']}）"

        task_blocks = [task_container(t) for t in tasks[:5]]
        if task_count > 5:
            task_blocks.append({
                "type": "TextBlock",
                "text": f"… 另有 {task_count - 5} 个任务未列出",
                "size": "Small",
                "isSubtle": True
            })

        card = {
            "type": "AdaptiveCard",
            "version": "1.5",
            "compact": {
                "type": "Row",
                "items": [
                    {"type": "StatusDot", "color": "Warning", "size": 8},
                    {"type": "Badge", "text": f"{task_count} 任务运行中", "style": "Warning"},
                    {
                        "type": "TextBlock",
                        "text": compact_text,
                        "weight": 1,
                        "color": "Warning"
                    },
                    {
                        "type": "ActionButton",
                        "title": "刷新",
                        "action": "refresh",
                        "style": "Subtle"
                    }
                ]
            },
            "body": [
                {
                    "type": "Container",
                    "style": "Warning",
                    "cornerRadius": 8,
                    "padding": [8, 12],
                    "items": [
                        {
                            "type": "Row",
                            "items": [
                                {"type": "TextBlock", "text": f"⚡ **后台任务 ({task_count})**", "weight": 1},
                                {"type": "Badge", "text": "进行中", "style": "Warning"}
                            ]
                        }
                    ]
                },
            ] + task_blocks + [
                {
                    "type": "Row",
                    "items": [
                        {
                            "type": "ActionButton",
                            "title": "🔄 刷新任务进度",
                            "action": "refresh",
                            "style": "Warning",
                            "weight": 1
                        }
                    ]
                }
            ]
        }
    else:
        # ==================== 全部空闲/无后台任务 ====================
        card = {
            "type": "AdaptiveCard",
            "version": "1.5",
            "compact": {
                "type": "Row",
                "items": [
                    {"type": "StatusDot", "color": "Good", "size": 6},
                    {"type": "TextBlock", "text": f"**{short_model}** 就绪", "weight": 1},
                    {"type": "Badge", "text": "空闲", "style": "Good"},
                ]
            },
            "body": [
                {
                    "type": "ColumnSet",
                    # gap=0：收紧两列间距。
                    "gap": 0,
                    "columns": [
                        {
                            "type": "Column",
                            "width": "1",
                            "items": [
                                {
                                    "type": "Metric",
                                    "label": "系统状态",
                                    "value": "全部空闲",
                                    "color": "Good",
                                    "subText": f"模型: {short_model}"
                                },
                                {
                                    "type": "ActionButton",
                                    "title": "🔍 扫描",
                                    "action": "refresh",
                                    "style": "Subtle"
                                }
                            ]
                        },
                        {
                            "type": "Column",
                            # 权重 1:1.5：左列只含「系统状态 + 按钮」，右列要摆 6 个指标，
                            # 等宽时右列被压窄、长数值（$0.2556、115.37M）会折行。
                            # 右列加大权重后：内容整体左移、且不再折行。
                            "width": "1.5",
                            "separator": True,
                            "gap": 2,
                            "items": [
                                metric_group([
                                    metric_column("输入", format_tokens(total_input)),
                                    metric_column("输出", format_tokens(total_output)),
                                    metric_column("总计", format_tokens(_as_int(total_input) + _as_int(total_output))),
                                ], gap=8),
                                metric_group([
                                    metric_column("输入", format_price(cost_in)),
                                    metric_column("输出", format_price(cost_out)),
                                    metric_column("缓存", format_price(cost_cache)),
                                ], gap=8),
                            ]
                        }
                    ]
                }
            ]
        }

    print(json.dumps(card, ensure_ascii=False))


if __name__ == "__main__":
    main()
