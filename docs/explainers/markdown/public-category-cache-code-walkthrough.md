---
title: PublicCategoryCache 源码讲解
template: doc
lang: zh
---

`PublicCategoryCache` 给 `GET /api/categories` 缓存启用分类列表。普通请求先读 Redis，未命中再查 MySQL。回填时检查版本，防止旧列表在分类变更后重新写入。

这种按需回填、数据变更后删键的做法叫 Cache-Aside。MySQL 保存分类的正式数据，Redis 保存供公开接口复用的查询结果。[Redis 官方 Cache-Aside 说明](https://redis.io/docs/latest/develop/use-cases/cache-aside/#how-redis-supports-the-solution)

## A 一次公开查询怎样走到缓存类

假设 LocalHub 有两个启用分类「户外运动」「桌游」，还有一个已停用的分类。访客打开活动页面，前端请求 `GET /api/categories`。这个接口要给所有访客同一份列表，里面只有启用分类。这样的数据适合整份存到同一个 Redis 键里。

`ActivityCategoryController.listEnabledCategories()` 把请求交给分类服务。服务用下面这一行把查询交给缓存类。拿到列表后，Controller 用 `ApiResponse.success(...)` 包装成接口响应。[公开分类 Controller](../../../src/main/java/com/localhub/category/controller/ActivityCategoryController.java#L30) · [分类 Service](../../../src/main/java/com/localhub/category/service/impl/ActivityCategoryServiceImpl.java#L40)

```java
return publicCategoryCache.getOrLoad(this::queryEnabledCategories);
```

`this::queryEnabledCategories` 是方法引用，可以写成 `() -> queryEnabledCategories()`。这里传进去的是一个可以稍后执行的查询。

参数类型 `Supplier<List<ActivityCategoryResponse>>` 表示「调用 `get()` 就能拿到一个分类列表」。缓存类决定什么时候调用 `get()`。命中缓存时，这次请求省下的就是这次查询。[Java 21 Supplier 文档](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/function/Supplier.html)

真正查询时，`queryEnabledCategories()` 用 Mapper 的 `selectList()` 读取 `activity_category` 表，筛出 `ENABLED`，按 `sortOrder` 升序，同序号再按 `id` 升序。`stream().map(this::toPublicResponse).toList()` 逐条把实体变成公开接口的 DTO，再收成一个列表。每条 DTO 有 `id`、`name`、`iconUrl` 和 `sortOrder`。这份排好序的 DTO 列表就是缓存类收到的查询结果。[分类查询](../../../src/main/java/com/localhub/category/service/impl/ActivityCategoryServiceImpl.java#L45) · [公开 DTO](../../../src/main/java/com/localhub/category/dto/ActivityCategoryResponse.java#L8)

## B Redis 里存的是什么

`@Service` 让 Spring 管理 `PublicCategoryCacheImpl`。构造器接收两个工具。`StringRedisTemplate` 负责对 Redis 读、写、删，键和值都按字符串处理。`JsonMapper` 负责在 Java 列表和 JSON 字符串之间转换。分类服务通过 `PublicCategoryCache` 接口调用这两个方法，Redis 操作和 JSON 转换由实现类完成。[缓存类的字段与构造器](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java) · [Spring Data Redis 的字符串模板](https://docs.spring.io/spring-data/redis/reference/redis/template.html)

两段 Lua 都放在 `src/main/resources/lua/`。Java 通过 `ClassPathResource` 指定文件位置，每个文件用一个静态 `DefaultRedisScript<Long>` 加载。执行时，`redis.execute()` 把键和参数传给脚本。[失效脚本](../../../src/main/resources/lua/evict-public-category-cache.lua) · [回填脚本](../../../src/main/resources/lua/refill-public-category-cache.lua)

键固定为 `localhub:cache:categories`。整张公开列表是这个键对应的一段文本。假设目前只有「桌游」这一条，写入的内容形如下面的 JSON。Controller 拿到 Java 列表之后才套上 `ApiResponse`。[缓存键定义](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java)

```json
[{"id":7,"name":"桌游","iconUrl":null,"sortOrder":20}]
```

另一个键 `{localhub:cache:categories}:version` 保存版本号。标签与列表键全名相同，两键因此同槽。管理端变更提交后推进版本。版本键不设 TTL，首次读不到时按版本 `0` 处理。

写入时，`writeValueAsString(categories)` 把列表变成 JSON 文本。读回来时，`readValue(json, CATEGORY_LIST_TYPE)` 需要知道两层类型。外层是 `List`，里面每一项是 `ActivityCategoryResponse`。只给 `List.class` 会丢掉元素类型，Jackson 通常会把 JSON 对象还原成 `Map`。

源码用 `new TypeReference<>() {}` 创建匿名子类，让 Jackson 取得完整的泛型类型。这里的 `<>` 从左侧字段声明推断类型，`{}` 表示子类的类体为空。[类型声明与读取](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java) · [Jackson Databind 的泛型集合示例](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-3.1.0/README.md#3-minute-tutorial-generic-collections-tree-model)

## C getOrLoad 如何处理首次访问和再次访问

```sequence num
访客 -> 分类服务: GET /api/categories
分类服务 -> Redis: MGET 分类列表和版本
Redis --> 分类服务: 列表不存在，版本为 7
分类服务 -> MySQL: 查询启用分类
MySQL --> 分类服务: 返回分类记录
分类服务 -> Redis: 版本仍为 7 时写入列表和 TTL
分类服务 --> 访客: 返回分类列表
访客 -> 分类服务: 再次请求分类列表
分类服务 -> Redis: MGET 分类列表和版本
Redis --> 分类服务: 返回列表 JSON
分类服务 --> 访客: 返回解析后的列表
```

`redis.opsForValue().multiGet(CACHE_KEYS)` 一次读取列表和版本。列表缺失时，应用用 `loadCategories.get()` 查 MySQL。回填时，把查库前读取的版本、列表 JSON 和 TTL 交给 Lua 脚本。脚本确认版本仍相同才执行 `SET`。跳过回填或写入失败时，本次请求仍可返回已经查到的列表。[Spring Data Redis 脚本执行](https://docs.spring.io/spring-data/redis/reference/redis/scripting.html)

再次访问时，只要键还在，且 JSON 能还原成非 `null` 的列表，就在 `return cached` 处结束。命中不会续期。假设 10:00 写入、10:08 命中，过期时间仍是约 10:10。`[]` 也会命中，因为它表示「上次查过，当前没有启用分类」，解析结果是一个空列表。文本 `null` 则会被解析成 Java `null`，触发重新查询。[命中判断](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java)

## D Redis 或 JSON 出错时，请求怎么走

| 出错的位置 | `getOrLoad()` 接下来做什么 |
| --- | --- |
| Redis `MGET` 抛出 `DataAccessException` | 记警告，直接 `return loadCategories.get()`。这个提前返回跳过本次回填。 |
| Redis 读成功，JSON 解析抛出 `JacksonException` | 记警告，继续查 MySQL，再尝试用新列表覆盖旧值。 |
| 查到了列表，序列化或回填脚本失败 | 记警告，把本次查到的列表返回给请求方。 |

`loadCategories.get()` 在这些 `try` 块之外。假如 MySQL 查询本身失败，数据库异常会继续向上传递。[异常处理所在的代码](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java)

## E 一次改名的事务从哪里开始

假设「桌游」已启用，Redis 也存着这个名字。管理员发出 `PUT /api/admin/categories/{id}`，要把它改成「桌面游戏」。Controller 调用分类服务的 `updateCategory()`。[管理端入口](../../../src/main/java/com/localhub/category/controller/AdminActivityCategoryController.java#L85)

这个方法标有 `@Transactional`，调用经过 Spring 的事务代理。可以把代理理解成包在方法外面的一层。进入方法前，它让事务管理器开启或加入事务。方法执行结束后，它再按事务状态决定如何收尾。[修改分类的方法](../../../src/main/java/com/localhub/category/service/impl/ActivityCategoryServiceImpl.java#L139) · [Spring 的 `@Transactional` 文档](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html)

`updateById()` 返回 `1`，表示 SQL 已影响一行。这时改名还可以随事务一起回滚。后面的 `evictAfterCommit()` 会先登记失效动作。对于这个普通管理请求，方法体正常返回后，Spring 先提交 MySQL，再执行登记的动作，然后把结果交回 Controller。[更新行数检查和回调注册](../../../src/main/java/com/localhub/category/service/impl/ActivityCategoryServiceImpl.java#L158)

如果调用方已经开启事务，默认传播行为 `REQUIRED` 会让 `updateCategory()` 加入现有事务。此时 `updateCategory()` 返回只意味着它这一段代码执行完了。外层事务成功提交时，回调才会执行。项目的回滚测试就用 `TransactionTemplate` 建了一个外层事务，依次调用改名和列表查询，最后用 `setRollbackOnly()` 要求 Spring 回滚。[测试中的外层事务](../../../src/test/java/com/localhub/category/service/impl/ActivityCategoryCacheIT.java) · [Spring 的 `REQUIRED` 传播规则](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html#tx-propagation-required)

## F 同一事务里查列表，为什么绕开 Redis

沿用测试中的调用顺序。外层事务刚改完名字，接着调用 `listEnabledCategories()`。这个查询方法本身没有标 `@Transactional`，但调用它的线程已经处于事务中。`getOrLoad()` 开头的 `isActualTransactionActive()` 会返回 `true`，因此直接执行 `loadCategories.get()`。这会在当前事务中查 MySQL，读到自己刚写入的「桌面游戏」。[事务内查询分支](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java) · [Spring 的事务状态 API](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronizationManager.html#isActualTransactionActive())

**读的时候**，Redis 可能还存着「桌游」，命中它就看不到刚改的名字。**写的时候**，如果提前把「桌面游戏」存进 Redis，其他请求就可能读到尚未提交的名字。即使 MySQL 随后回滚，Redis 里那份列表也不会跟着撤销。代码在这里同时跳过了 Redis 读取和回填。只要有实际事务就走这条分支，外层只读事务也一样。

源码注释提到了「脏读」。如果应用把未提交的结果放进共享缓存，其他请求就可能从 Redis 读到它。改名的事务自己查到「桌面游戏」是正常的事务内读取。

## G Spring 什么时候执行失效回调

新增、修改、停用这三个写方法成功写库后，都会调用 `evictAfterCommit()`。这个方法把一个实现了 `afterCommit()` 的对象交给 `registerSynchronization(...)`。Spring 将它登记在当前线程的事务同步中。`isActualTransactionActive()` 用于查询路径判断当前是否有实际事务，`registerSynchronization(...)` 则用于给写事务登记后续动作。注册要求事务同步已经激活，脱离这个上下文调用会抛出 `IllegalStateException`。[回调注册代码](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java) · [Spring 的注册 API](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronizationManager.html#registerSynchronization(org.springframework.transaction.support.TransactionSynchronization))

```flow
写入 MySQL -> 注册失效回调 -> {事务结果}
{事务结果} -> Lua 推进版本并删键: 提交成功
{事务结果} -> 结束事务: 回滚
Lua 推进版本并删键 -> 下次未命中时重建列表: 失效成功
```

提交成功时，Spring 在同一次提交流程中调用 `afterCommit()`。回调执行失效脚本，先用 `INCR` 推进版本，再用 `DEL` 删除列表。Redis 在同一个 Lua 脚本中执行这两步。回滚时，Spring 跳过这个回调。[Spring 的 `afterCommit()` 文档](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html#afterCommit())

在提交前删键，会让接着查库的请求有机会读到尚未更新的分类。提交后执行失效，可以处理这个次序。已经在查库的请求则靠版本校验约束回填。

## H 版本变化后为什么写不回旧列表

请求 A 缓存未命中时看到版本 7，随后查到了含「桌游」的旧列表。管理员提交停用，失效脚本把版本推进到 8 并删键。A 的回填脚本对比两个版本，发现不同就跳过写入。A 已经读到的列表仍可用于本次响应。

版本比较与写入在一个脚本内，Redis 不会在两步之间执行另一个请求。如果 A 先写入，随后的失效脚本会删掉那份列表。管理员失效成功后到来的请求会使用新版本，未命中时从 MySQL 重建列表。[Redis 脚本原子执行](https://redis.io/docs/latest/develop/programmability/eval-intro/)

MySQL 提交与执行 Redis 脚本仍是两步。如果失效脚本失败，应用记录警告，已有缓存按剩余 TTL 过期。多个请求同时未命中时也可能各自查库。
