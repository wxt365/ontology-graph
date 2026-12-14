# HTTP认证与开销

HTTP保留无会话Basic及单服务账号，BCrypt强度10不变。业务与Bolt/Doris账号彼此独立；账号或密码配置变更必须重启，当前不提供在线凭据热更新。

`graph.http.authentication-cache-millis`（环境变量`GRAPH_HTTP_AUTHENTICATION_CACHE_MILLIS`）默认30000毫秒，范围0～60000，0关闭。每实例只缓存一条成功凭据的HMAC-SHA256摘要与单调时钟截止时间。HMAC使用实例随机32字节密钥，用户名按字节长度分隔，不保存明文密码、BCrypt散列、请求详情或Authentication对象。重启生成新密钥并清空缓存。超时后重新经过原ProviderManager，失败不缓存，也不覆盖已有成功摘要。

每次命中创建独立User及已清除凭据的认证令牌，详情仅来自当前请求。热命中不等待错误密码验证；冷命中在实例内单飞。缓存容量固定1，不能用不同用户名或错误密码制造无界条目。已有请求长度、重复Authorization头及72字节密码限制继续在Spring Security过滤器内执行，缓存不能绕过这些校验。两个节点各自验证，不共享缓存或隐式互信。匿名回环模式仍无需认证。

指标不包含账号、凭据、图名和原文：`ontograph.http.authentication{outcome=verified|cached|rejected}`计数，`ontograph.http.authentication.duration`认证墙钟时间，`ontograph.http.authentication.cpu`可用时记录当前线程CPU时间。Doris继续使用独立`ontograph.doris.statement.duration`。

真实HTTP入口基准位于`HttpAuthenticationDorisTest.authentication_realEntrySeparatesCredentialCpuFromDorisTime`，关闭缓存与60000毫秒缓存各启动一个隔离服务；schema读取入口不访问Doris，另外4次计数查询通过Doris实际执行。12次schema请求的本机样本：

| 缓存 | HTTP总时间 | 认证墙钟 | 认证CPU | Doris语句 |
|---|---:|---:|---:|---:|
| 关闭 | 1102.226 ms | 1062.089 ms | 1035.660 ms | 0 |
| 60000 ms | 31.048 ms | 0.894 ms | 0.850 ms | 0 |

对应4次查询各执行4条Doris语句；本轮Doris阶段分别68.809与71.379毫秒，受预热、数据库和调度影响，不能把该差异归因于认证缓存。每个服务19次认证分别验证19次/缓存0次与验证1次/缓存18次。以上只支持消除重复成功认证CPU开销的结论，不是吞吐、并发容量或生产稳定性证明。确定性测试另覆盖期限、关闭、主体/错误密码隔离、实例隔离、独立令牌与请求详情、冷成功单飞、错误凭据阻塞时热命中仍返回。
