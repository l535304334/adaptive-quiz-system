# 项目工作规则（AGENTS.md）

本文件面向在本仓库中工作的 AI 代理与人类贡献者，补充 README 未覆盖的工程约束。

## 项目边界

- 本仓库是自适应刷题系统的唯一正式仓库，包含后端、前端、数据库脚本、离线实验与文档。
- 不引入与 LinUCB 自适应推荐无关的新功能；不改变"前后端分离 + 模块化单体后端"的既定架构。
- 不升级依赖大版本，不重构业务逻辑，除非任务明确要求并给出回归证据。

## 常用命令

```bash
# 后端（188 项离线测试，无需数据库）
mvn -B -ntp -f backend/pom.xml test

# 前端
npm --prefix frontend ci
npm --prefix frontend run typecheck
npm --prefix frontend test
npm --prefix frontend run build

# 数据库种子校验
python -m unittest discover -s db

# 离线仿真与跨语言数值复算
python -m unittest discover -s experiments        # 需要 matplotlib
python -m unittest discover -s experiments/fixtures
```

## 代码与数据约定

- Java 17；后端按 `auth / practice / question / recommendation / records / shared` 分包，依赖方向为 Controller → Service → Mapper。
- 前端 Vue 3 + TypeScript；入口为 `frontend/src/main.ts`，接口封装在 `frontend/src/api/`，页面组件为 `frontend/src/*.vue`，测试在 `frontend/test/`。
- 数据库变更必须同时更新 `backend/src/main/resources/db/migration/` 与 `docs/architecture.md` 中的数据契约说明。
- 不提交真实题库、用户学习数据、浏览器导出、`.env`、真实凭据或本机绝对路径。
- 冻结配置 `experiments/config/main.frozen.json` 含 SHA256 校验，修改需同步更新校验值并说明原因。

## 提交与发布

- 使用分支开发，不直接推送 `main`；不强制推送、不重写已发布历史。
- 提交前检查 `git status`、`git diff`、`git diff --check`，并运行受影响模块的测试。
- 提交身份：`l535304334 <275026433+l535304334@users.noreply.github.com>`。
- 不擅自修改仓库可见性、不删除 Release/标签、不创建未经确认的 PR。

## 文档

- README 是项目门面，数字与命令必须来自实测；无法验证的内容标注"未验证"。
- 架构与数据契约以 `docs/architecture.md` 为准；README 面向使用者的说明必须与实测一致，不写入无法验证的内容。
