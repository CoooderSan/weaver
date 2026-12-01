## 动机

<!-- 为什么需要这个改动？关联 issue：Fixes # -->

## 改动

<!-- 做了什么，关键取舍是什么。涉及 contracts/ 或 schema 时说明兼容性。 -->

## 验证

- [ ] `pnpm build && pnpm verify`
- [ ] `./mvnw -f apps/platform-api/pom.xml verify`（未跑请说明原因）
- [ ] 涉及合同变更时，同步更新了 `contracts/` 与对应契约测试

实际执行的命令与结果：

```text

```

## 检查

- [ ] 不含内网地址、内网 IP、私有镜像仓库、令牌或真实业务数据
- [ ] 提交已用 `git commit -s` 签署 DCO
- [ ] 用户可见的行为变更已追加到 `CHANGELOG.md` 的 `Unreleased`
- [ ] 大改动已先开 issue 讨论过
