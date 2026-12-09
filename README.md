# 自适应刷题系统（Adaptive Quiz System）

面向计算机数据结构（DS01–DS08 八章知识体系）的**上下文多臂老虎机（LinUCB）自适应刷题系统**。项目采用前后端分离架构与模块化单体后端，支持在线策略决策、修订快照隔离、单事务幂等提交，并配套独立的 Python 离线仿真与跨语言数值审计工具链。

---

## 核心特性

- **在线 LinUCB 自适应推荐（Java 17 原生实现）**
  - 按 `学习者 × 章节（8 臂）` 独立维护 7 维上下文线性模型（ $A_k \in \mathbb{R}^{7\times 7}$ ， $b_k \in \mathbb{R}^7$ ），基于 Apache Commons Math Cholesky 正定分解求解。
  - 在线发题时冻结 7 维特征、目标难度、题目修订号与判分快照；有效作答提交时在**同一数据库事务**中原子完成作答落库、进度推进、模型矩阵更新与幂等结果记录。
  - 确定性同分打破机制（容差 $10^{-9}$ 内优先低智能曝光章节与字典序章码），保证跨语言（Java / Python）逐行复算误差满足 $\text{abs} \le 10^{-10}$ 且 $\text{rel} \le 10^{-9}$。
- **三种练习模式与四态会话状态机**
  - 支持 **智能练习（`SMART`）**、**专项练习（`SPECIAL`）** 与 **错题练习（`WRONG`）**。
  - 会话状态（`ACTIVE` / `COMPLETED` / `FINISHED` / `EXHAUSTED`）与题项状态（`ISSUED` / `ANSWERED` / `SKIPPED` / `CANCELLED`）由 MySQL 8 生成列唯一约束与 `CHECK` 约束联合保障；刷新页面可无损恢复当前待答题项。
- **双角色认证与题库修订隔离**
  - 基于 Spring Security 会话认证与 CSRF 保护，严格区分学习者（`LEARNER`）与管理员（`ADMIN`）权限。
  - 题目支持 `DRAFT` → `APPROVED` / `DISABLED` 审校发布流与乐观锁 `revision` 递增；历史在途待答题项始终按发题快照判分，不受后续题干或答案编辑影响。
- **独立离线仿真与跨语言数值验证**
  - `experiments/` 提供预注册冻结配置的 30 种子 × 60 学习者 × 100 步离线对比仿真（LinUCB vs Random / Weakest-first / SM-2-inspired）、单因素参数敏感性分析、混合模式实验以及 Java/Python 数值一致性探针。

---

## 技术栈

| 层级 | 核心技术与版本 |
|---|---|
| 后端服务 | Java 17、Spring Boot `3.5.16`、Spring Security、Spring JDBC、Apache Commons Math `3.6.1`、MySQL Connector/J |
| 前端应用 | Vue `3.5.45`、TypeScript `5.9.3`、Vite `7.3.8`（Node.js `>= 22.12.0`） |
| 数据存储 | MySQL 8.0（InnoDB、`utf8mb4_0900_bin`、UTC 会话，8 张核心表见 `V1__baseline.sql`） |
| 离线实验与工具 | Python 3.13、`numpy`、`pandas`、`matplotlib` |

---

## 核心算法简述

在智能练习（`SMART`）模式下，系统为每个候选章节臂 $k \in \{\text{DS01}, \dots, \text{DS08}\}$ 构造 7 维归一化上下文向量 $x_k \in [0, 1]^7$（含偏置项、全局与章内近期表现、平滑正确率 $q_{\text{before}}$、练习频次及时间间隔特征），并以 Cholesky 分解求解得分：

$$\hat{\theta}_k = A_k^{-1} b_k, \qquad p_k = \hat{\theta}_k^\top x_k + \alpha \sqrt{x_k^\top A_k^{-1} x_k}$$

当学习者完成有效作答后，系统根据发题时冻结的 $q_{\text{before}}$ 与题目难度系数 $d$ 计算挑战加权代理奖励：

$$c = 0.35 \cdot d + 0.65 \cdot (1 - |d - q_{\text{before}}|), \qquad r = \begin{cases} 0.70 + 0.30 \cdot c & \text{答对} \\ 0 & \text{答错} \end{cases}$$

并执行在线增量更新（错答同样更新协方差矩阵 $A_k$，保持 $b_k$ 不变）：

$$A_k \leftarrow A_k + x_k x_k^\top, \qquad b_k \leftarrow b_k + r \cdot x_k$$

更多系统分层、数据库 8 表契约、状态机与数值边界细节请参阅 [docs/architecture.md](docs/architecture.md)。

---

## 系统架构

前端 Vue 3 SPA → REST `/api/v1` → Spring Boot 模块化单体（auth / practice / question / recommendation / records / shared）→ MySQL 8；离线实验是独立的 Python 工具链。认证使用 Spring Security 会话与 CSRF 保护；LinUCB 模型按“用户 × 章节”存储。

## 项目目录结构

```text
.
├── README.md                                  # 项目总览与复现说明
├── .gitignore                                 # 安全忽略规则（排除凭据、构建产物与本地文件）
├── backend/                                   # Spring Boot 3.5 + Java 17 后端
│   ├── pom.xml                                # Maven 构建与依赖配置
│   └── src/
│       ├── main/java/app/quiz/
│       │   ├── auth/                          # 会话认证、CSRF、角色守卫与首管理员初始化
│       │   ├── question/                      # 题库管理、修订控制、审校与种子导入
│       │   ├── practice/                      # 三模式练习、事务协调与幂等处理
│       │   ├── recommendation/                # 7 维 LinUCB 评分、Cholesky 求解与更新内核
│       │   ├── records/                       # 学习历史、错题本与章节统计查询
│       │   └── shared/                        # 公共工具与数据库目标身份校验
│       ├── main/resources/
│       │   ├── application.yml                # 环境变量驱动的应用配置（无硬编码凭据）
│       │   └── db/migration/V1__baseline.sql  # MySQL 8.0 八表基线建表脚本
│       └── test/java/app/quiz/                # 188 项后端单元与契约测试
├── frontend/                                  # Vue 3 + TypeScript + Vite 前端
│   ├── package.json                           # 前端依赖与脚本
│   ├── vite.config.ts                         # 同源 /api 代理配置
│   ├── src/                                   # 登录、三模式练习、记录/错题、管理员题库页面
│   └── test/                                  # 前端单元测试与端到端脚本
├── db/                                        # 数据库校验工具与演示种子
│   ├── README.md                              # 数据库初始化、种子校验与环境说明
│   ├── validate_seed.py                       # 题库结构、配额与审校摘要离线校验器
│   ├── test_validate_seed.py                  # 校验器单元测试
│   ├── seeds/                                 # 演示种子 (demo-v1.json) 与审校示例
│   └── course_*.py / formal_g4_g5.py          # 本地独立 MySQL 实例启停与联跑脚本
├── experiments/                               # Python 离线仿真与跨语言数值复算
│   ├── README.md                              # 离线仿真与数值夹具复现指南
│   ├── simulation.py / formal_run.py          # 离线仿真主引擎
│   ├── analyze.py / formal_analyze.py         # 配对重采样统计与绘图脚本
│   ├── config/                                # 预注册冻结配置 (main.frozen.json) 与 smoke 配置
│   ├── fixtures/                              # Java/Python 数值一致性探针与 G4 行回放校验器
│   └── requirements-windows.txt               # 锁定依赖版本清单
└── docs/                                      # 系统架构文档与离线实验图表
    ├── architecture.md                        # 分层架构、数据模型、状态机与算法设计
    └── figures/                               # 离线仿真结果可视化图表
```

---

## 快速开始

### 1. 环境要求

- **JDK 17+** 与 **Maven 3.9+**
- **Node.js `>= 22.12.0`** 与 **npm 11+**
- **MySQL 8.0.17+**（仅完整联跑需要；离线测试与前端预览不依赖数据库）
- **Python 3.13**（运行离线仿真与数值校验脚本）

### 2. 运行全量离线回归测试（无需数据库）

在项目根目录执行：

```bash
# 后端 188 项离线单元测试（含 LinUCB 数值边界、状态机、权限与表结构契约）
mvn -B -ntp -f backend/pom.xml test

# 前端类型检查、19 项单元测试与生产构建
npm --prefix frontend ci
npm --prefix frontend run typecheck
npm --prefix frontend test
npm --prefix frontend run build

# 数据库种子校验单元测试（7 项）
python -m unittest discover -s db

# 离线仿真与 G4 跨语言数值复算单元测试（20 + 12 项）
python -m unittest discover -s experiments
python -m unittest discover -s experiments/fixtures
```

> 说明：`experiments/test_formal_analysis.py` 含 2 项测试并依赖 `matplotlib`（见 `experiments/requirements-windows.txt`）。本次维护分支在安装 matplotlib 后执行 `python -m unittest discover -s experiments`，**完整 20 项全部通过**；若未安装该依赖，unittest 会将导入失败记为 1 个错误（其余 18 项通过）。Windows 下请保留仓库根目录的 `.gitattributes`，它禁止 Git 对 `experiments/config/main.frozen.json` 做换行符转换，确保冻结配置的 SHA256 校验一致。

### 3. 本地启动预览

#### 方式 A：无数据库健康预览

启动后端（关闭数据库开关，监听回环地址 `127.0.0.1`）：

```bash
mvn -B -ntp -f backend/pom.xml package -DskipTests
java -jar backend/target/quiz-backend-0.1.0-SNAPSHOT.jar \
  --server.address=127.0.0.1 \
  --server.port=8080 \
  --QUIZ_ADMIN_INIT_ENABLED=false \
  --QUIZ_AUTH_DB_ENABLED=false \
  --QUIZ_QUESTION_DB_ENABLED=false \
  --QUIZ_PRACTICE_DB_ENABLED=false
```

另开终端启动前端开发服务器（默认通过 Vite 代理转发 `/api` 到 `http://127.0.0.1:${QUIZ_BACKEND_PORT}`）：

```bash
npm --prefix frontend run dev
```

访问 `http://127.0.0.1:5173`，后端健康检查接口为 `GET /api/v1/health`。

#### 方式 B：连接本地 MySQL 8.0 完整运行

1. 创建空库（`utf8mb4`），执行 [backend/src/main/resources/db/migration/V1__baseline.sql](backend/src/main/resources/db/migration/V1__baseline.sql) 建立 8 张核心表。
2. 参考 [db/README.md](db/README.md) 校验并导出 `db/seeds/demo-v1.json` 演示题库。
3. 通过环境变量注入数据库连接与账号凭据（切勿写入代码或提交到仓库）：
   - `QUIZ_BACKEND_PORT`（默认 `8080`）
   - `QUIZ_AUTH_DB_ENABLED=true`、`QUIZ_AUTH_DB_URL`、`QUIZ_AUTH_DB_USER`、`QUIZ_AUTH_DB_PASSWORD`
   - `QUIZ_QUESTION_DB_ENABLED=true`、`QUIZ_QUESTION_DB_URL`、`QUIZ_QUESTION_DB_USER`、`QUIZ_QUESTION_DB_PASSWORD`
   - `QUIZ_PRACTICE_DB_ENABLED=true`、`QUIZ_PRACTICE_DB_URL`、`QUIZ_PRACTICE_DB_USER`、`QUIZ_PRACTICE_DB_PASSWORD`

---

## 离线仿真实验结果（C1-G）

离线仿真在预注册冻结配置 [experiments/config/main.frozen.json](experiments/config/main.frozen.json) 下执行：每组 **30 个随机种子 × 60 名虚拟学习者 × 10 会话（共 100 步）**，主实验四组共 **720,000 次决策**。主指标为第 100 步更新后 8 章 × 3 难度均衡独立测验期望正确率相对初始值的提升（百分点，pp），区间为 10,000 次同种子重采样 95% 百分位区间。

| 主实验策略 | 平均提升（pp） | 样本 SD | 95% 区间 | 与 LinUCB 同种子差值（pp） |
|---|---:|---:|---:|---:|
| **LinUCB** (α=1, β=0.3, λ=1) | **7.099** | 0.233 | [7.017, 7.178] | — |
| Random | 10.106 | 0.123 | [10.064, 10.150] | -3.007 [-3.083, -2.939] |
| Weakest-first | 10.718 | 0.096 | [10.684, 10.752] | -3.619 [-3.706, -3.532] |
| SM-2-inspired | 10.725 | 0.102 | [10.689, 10.760] | -3.626 [-3.712, -3.545] |

> **客观分析**：在未建模遗忘、且按各章等权评测的虚拟学习者环境中，纯 LinUCB 以“即时挑战加权正确代理奖励”为优化目标，会相对偏向掌握度较高、即时奖励更稳健的章节，导致全章均衡测验终点的提升低于强覆盖启发式基线；而在单因素敏感性实验中，增大探索系数（α = 2 时提升至 **8.867 pp**）或减小正则化（λ = 0.1 时提升至 **8.829 pp**）以及引入专项/错题混合反馈（混合组相对纯 SMART 提升 **+1.067 pp**，95% 区间 `[1.000, 1.135]`）均显著缓解了覆盖收缩问题。

### 学习曲线与章节覆盖分布

![学习曲线对比](docs/figures/learning-curve.png)

![章节覆盖与难度分布](docs/figures/coverage-and-difficulty.png)

### 超参数单因素敏感性分析

![超参数单因素敏感性分析](docs/figures/sensitivity.png)

完整离线复现命令请参阅 [experiments/README.md](experiments/README.md)。

---

## 测试与验证摘要

| 模块 | 测试命令 | 覆盖内容 |
|---|---|---|
| Java 后端 | `mvn -B -ntp -f backend/pom.xml test` | 188 项单元测试：认证/CSRF、题库审校与修订、三模式事务与幂等、LinUCB 矩阵与 Cholesky 边界、MySQL 建表契约 |
| Vue 前端 | `npm --prefix frontend run typecheck && npm --prefix frontend test && npm --prefix frontend run build` | TypeScript 静态类型检查、19 项前端状态/交互单元测试与 Vite 生产构建 |
| 数据库工具 | `python -m unittest discover -s db` | 7 项种子结构、配额、内容摘要与审校绑定测试 |
| 离线实验与数值复算 | `python -m unittest discover -s experiments` & `experiments/fixtures` | 20 项仿真确定性与配对统计测试 + 12 项 G4 跨语言原始行复算测试 |

---

## 已知限制与许可证

- 离线测试不需要数据库；完整联跑与集成测试需要 MySQL 8.0.17+。
- `experiments` 的 2 项分析测试需要 `matplotlib`；未安装时 unittest 会记录 1 个导入错误。
- 项目当前**未声明 LICENSE**，默认保留所有权利；Public ≠ Open Source。是否需要开源由作者决定。
- 真实题库、用户学习数据与本地证据不入库。

## 隐私与安全说明

- 本仓库仅包含脱敏后的核心工程源码、演示种子、离线仿真代码、架构文档与仿真图表。
- 所有数据库连接凭据、会话密钥均通过运行时环境变量注入；不包含任何个人身份信息、真实生产凭据或第三方受限题库。
