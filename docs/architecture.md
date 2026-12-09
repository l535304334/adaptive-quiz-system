# 系统架构与核心设计说明

本文档说明自适应刷题系统的模块划分、数据模型、练习状态机、在线 LinUCB 数值实现与跨语言复算设计。

---

## 1. 总体分层架构

系统采用**前后端分离 + 模块化单体后端 + 独立离线仿真**的分层结构：

```text
Vue 3 + TypeScript + Vite (frontend/)
        │  同源 /api/v1 REST (Cookie 会话 + CSRF)
        ▼
Spring Boot 3.5 模块化单体 (backend/)
 ├── auth/             会话认证、BCrypt 哈希、CSRF 与角色守卫 (LEARNER / ADMIN)
 ├── question/         题库分页筛选、草稿/编辑/停用、乐观锁 revision 与审校发布
 ├── practice/         三模式练习编排、单事务原子提交、幂等协调与截止保护
 ├── recommendation/   7 维上下文构造、Cholesky 正定求解与 LinUCB 在线更新
 ├── records/          学习历史明细、当前错题集与章节统计查询
 └── shared/           公共校验与数据库实例身份核验
        │  Spring JDBC (UTC 会话 + InnoDB 事务)
        ▼
MySQL 8.0 (backend/src/main/resources/db/migration/V1__baseline.sql)
        │  独立离线验证（在线服务不调用 Python）
        ▼
Python 离线仿真与数值审计 (experiments/ & db/)
```

---

## 2. 数据库核心表结构（8 表）

建表脚本位于 [V1__baseline.sql](../backend/src/main/resources/db/migration/V1__baseline.sql)，统一采用 `InnoDB`、`utf8mb4_0900_bin` 与 `DATETIME(6)`（UTC 会话）：

| 表名 | 核心职责 | 关键约束与设计 |
|---|---|---|
| `users` | 学习者与管理员账号 | 账号正则 `CHECK`、角色 `LEARNER`/`ADMIN`、状态 `ENABLED`/`DISABLED` |
| `knowledge_points` | 8 个数据结构章节（DS01–DS08） | 唯一章码 `code` 与排序 `sort_order` |
| `questions` | 题库主体 | 题型 `SINGLE`/`MULTIPLE`/`TRUE_FALSE`、难度 `EASY`/`MEDIUM`/`HARD`、审校状态 `DRAFT`/`APPROVED`/`DISABLED` 与递增版本号 `revision` |
| `practice_sessions` | 练习会话 | 四态 `ACTIVE`/`COMPLETED`/`FINISHED`/`EXHAUSTED`；通过存储生成列 `active_user_id` 保证同一学习者最多只有一个进行中会话 |
| `session_items` | 会话内已发题项 | 四态 `ISSUED`/`ANSWERED`/`SKIPPED`/`CANCELLED`；通过存储生成列 `issued_session_id` 保证同一会话最多只有一个待答题项；持久化发题时的 `public_snapshot`、`grading_snapshot`、`context_snapshot` 与 `recommendation_snapshot` |
| `answer_attempts` | 有效作答历史 | 记录作答选项、正误判定、奖励值与提交时间，作为错题统计与历史特征窗口数据源 |
| `linucb_model_states` | 在线推荐模型状态 | 按 `(user_id, knowledge_point_id)` 持久化 $7\times 7$ 矩阵 $A$、7 维向量 $b$、乐观锁版本号 `version` 与有效更新次数 |
| `command_idempotency` | 写操作幂等记录 | 绑定请求幂等键与载荷摘要，同键重放返回原结果、异载荷冲突拒绝写入 |

---

## 3. 会话与题项状态机

### 会话四态

- `ACTIVE`：练习进行中，允许发题、提交作答、跳过或主动结束。
- `COMPLETED`：有效作答数达到 `target_count`（`end_reason = TARGET_REACHED`）。
- `FINISHED`：学习者主动提前结束（`end_reason = USER_REQUEST`），同时将当前未答的 `ISSUED` 题项原子转为 `CANCELLED`。
- `EXHAUSTED`：当前模式下已无可用候选题目（`end_reason = CANDIDATE_EXHAUSTED`）。

### 题项四态与快照隔离

- `ISSUED` → `ANSWERED`（有效提交，推进 `completed_count` 并更新 LinUCB 模型）
- `ISSUED` → `SKIPPED`（跳过题目，不计入有效进度，不更新模型）
- `ISSUED` → `CANCELLED`（会话提前结束时原子取消）
- **刷新恢复**：若会话已存在 `ISSUED` 题项，再次请求发题直接返回该原题项。
- **修订隔离**：管理员修改题目会递增 `revision`，但已在途的 `ISSUED` 题项始终依据发题时冻结的 `grading_snapshot` 判分，保证历史记录不可篡改。

---

## 4. 在线 LinUCB 数值实现与跨语言复算

核心实现位于 [LinUcbRecommendation.java](../backend/src/main/java/app/quiz/recommendation/LinUcbRecommendation.java) 与 [LinUcbMath.java](../backend/src/main/java/app/quiz/recommendation/LinUcbMath.java)：

1. **7 维特征构造（`context-v1`）**：
   - 基于最近 20 次全局作答窗口（`GLOBAL_WINDOW = 20`）与最近 5 次章内作答窗口（`CHAPTER_WINDOW = 5`）、先验均值 `prior_mu = 0.5`、先验强度 `prior_kappa = 4`、计数缩放 `count_scale = 10`、间隔天数缩放 `elapsed_days_scale = 3` 与未练章节默认间隔特征 `0.5`，构造全部落在 $[0, 1]$ 的 7 维向量 $x$ （其中 $x_0 = 1$ ， $x_3 = q_{\text{before}}$ ）。
2. **数值稳定性保障**：
   - 使用 Apache Commons Math `CholeskyDecomposition` 对称正定分解求解 $A^{-1} b$ 与 $A^{-1} x$；对所有浮点运算执行有限值（`finite`）校验，对微负方差误差在 $[-10^{-12}, 0)$ 内钳制为零，超出阈值直接抛出数值异常并回滚事务。
3. **确定性同分打破**：
   - 章节臂选臂时，所有与最高分差距在 $10^{-9}$ 容差内的候选臂按“历史智能曝光次数升序 → 章码字典序”打破同分。
   - 章节内选具体题目时，按与目标难度距离最近 → 难度序 → 曝光次数升序 → 上次发题时间升序 → 题码字典序选择。
4. **跨语言数值审计**：
   - [experiments/fixtures/check_c1d.py](../experiments/fixtures/check_c1d.py) 与 [experiments/fixtures/C1DProbe.java](../experiments/fixtures/C1DProbe.java) 用于对照 Python 与 Java（Commons Math 3.6.1）的数值计算一致性。
   - [experiments/fixtures/check_g4_rows.py](../experiments/fixtures/check_g4_rows.py) 可根据真实在线请求与数据库模型行快照，独立复算全部 7 维特征、Cholesky SPD、奖励值与 $A/b$ 矩阵更新，并验证其余 7 个未选臂保持零变化。

---

## 5. 安全与权限边界

- **认证与防伪**：密码使用 BCrypt 哈希存储；会话 Cookie 默认启用 `HttpOnly` 与 `SameSite=Lax`；所有状态变更接口均校验 CSRF Token。
- **数据隔离**：学习记录、当前错题集与 LinUCB 模型状态严格按当前登录用户的 `user_id` 隔离；学习者端在作答提交前不会返回标准答案与解析。
- **凭据外置**：所有数据库地址、账号与密码均通过环境变量注入，不写入配置文件或版本控制。
