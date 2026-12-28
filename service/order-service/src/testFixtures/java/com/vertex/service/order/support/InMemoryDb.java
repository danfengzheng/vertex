package com.vertex.service.order.support;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.beans.BeanWrapperImpl;

import java.lang.reflect.Proxy;
import java.beans.IntrospectionException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 测试用的内存表：把 MyBatis-Plus Mapper 接口接到一张内存表上，不依赖数据库。
 * <p>
 * 支持 TARGET 调仓和持仓管理用到的 Mapper 方法：insert / updateById / update(entity, wrapper) /
 * selectById / selectOne / selectList / selectCount / deleteById。
 * 查询条件支持等值、IN、IS NULL；列级更新支持直接赋值和 {@code realized_pnl = COALESCE(...) - ?}。
 * 其它用法直接抛异常，避免测试在没意识到的情况下走不到真实逻辑。
 * </p>
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class InMemoryDb {

    /** 每次调用 Mapper 前的回调（实体类型, 方法名），用来在指定步骤注入失败 */
    private BiConsumer<Class<?>, String> beforeCall;

    private final Map<Class<?>, Table<?>> tables = new LinkedHashMap<>();

    /** 只执行 wrapper 里的 SET 部分，供用 mock mapper 的测试让列级更新生效 */
    public static <T> int applySet(Class<T> type, T row, Wrapper<T> wrapper) {
        Table<T> table = new Table<>(type);
        BeanWrapperImpl bean = new BeanWrapperImpl(row);
        Assignment.parse(wrapper).forEach(a -> a.apply(table, bean));
        return 1;
    }

    public <T, M> M mapper(Class<M> mapperType, Class<T> entityType) {
        Table<T> table = (Table<T>) tables.computeIfAbsent(entityType, Table::new);
        return (M) Proxy.newProxyInstance(mapperType.getClassLoader(), new Class[]{mapperType}, (proxy, method, args) -> {
            String name = method.getName();
            if (name.equals("toString")) {
                return "InMemoryDb(" + entityType.getSimpleName() + ")";
            }
            if (name.equals("hashCode")) {
                return System.identityHashCode(proxy);
            }
            if (name.equals("equals")) {
                return proxy == args[0];
            }
            if (beforeCall != null) {
                beforeCall.accept(entityType, name);
            }
            return switch (name) {
                case "insert" -> table.insert((T) args[0]);
                case "updateById" -> table.updateById((T) args[0]);
                case "update" -> table.update((T) args[0], (Wrapper<T>) args[1]);
                case "selectById" -> table.selectById(args[0]);
                case "selectOne" -> table.select((Wrapper<T>) args[0]).stream().findFirst().orElse(null);
                case "selectList" -> args.length == 1 && args[0] instanceof Wrapper
                        ? table.select((Wrapper<T>) args[0]) : List.of();
                case "selectCount" -> (long) table.select((Wrapper<T>) args[0]).size();
                case "deleteById" -> table.deleteById(args[0]);
                default -> throw new UnsupportedOperationException("InMemoryDb 不支持 " + entityType.getSimpleName() + "." + name);
            };
        });
    }

    public InMemoryDb beforeCall(BiConsumer<Class<?>, String> hook) {
        this.beforeCall = hook;
        return this;
    }

    public <T> List<T> rows(Class<T> entityType) {
        Table<T> table = (Table<T>) tables.get(entityType);
        return table == null ? List.of() : List.copyOf(table.rows.values());
    }

    // ─── 事务模拟：快照 → 提交丢弃快照 / 回滚恢复快照 ─────────────

    private Map<Class<?>, Map<Object, Object>> snapshot;

    /** 记录所有表的快照（逐行复制） */
    public void snapshot() {
        Map<Class<?>, Map<Object, Object>> copy = new LinkedHashMap<>();
        tables.forEach((type, table) -> {
            Map<Object, Object> rows = new LinkedHashMap<>();
            table.rows.forEach((id, row) -> rows.put(id, copy(row)));
            copy.put(type, rows);
        });
        snapshot = copy;
    }

    public void commit() {
        snapshot = null;
    }

    @SuppressWarnings("unchecked")
    public void rollback() {
        if (snapshot == null) {
            return;
        }
        tables.forEach((type, table) -> {
            table.rows.clear();
            table.rows.putAll((Map) snapshot.getOrDefault(type, Map.of()));
        });
        snapshot = null;
    }

    /** 逐字段复制一行（测试里用来模拟“加锁前读到的持仓对象”） */
    public static Object copyOf(Object row) {
        return copy(row);
    }

    private static Object copy(Object row) {
        try {
            Object copy = row.getClass().getDeclaredConstructor().newInstance();
            for (java.beans.PropertyDescriptor property
                    : java.beans.Introspector.getBeanInfo(row.getClass()).getPropertyDescriptors()) {
                if (property.getReadMethod() != null && property.getWriteMethod() != null) {
                    property.getWriteMethod().invoke(copy, property.getReadMethod().invoke(row));
                }
            }
            return copy;
        } catch (ReflectiveOperationException | java.beans.IntrospectionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?> wrapper(Wrapper<?> wrapper) {
        if (!(wrapper instanceof com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?> abstractWrapper)) {
            throw new UnsupportedOperationException("InMemoryDb 只支持 MyBatis-Plus 的 AbstractWrapper");
        }
        return abstractWrapper;
    }

    // ─── 表 ─────────────────────────────────────────────────────

    static final class Table<T> {
        final Class<T> type;
        final TableInfo info;
        final Map<Object, T> rows = new LinkedHashMap<>();
        final AtomicLong seq = new AtomicLong(100);

        Table(Class<T> type) {
            this.type = type;
            TableInfo existing = TableInfoHelper.getTableInfo(type);
            this.info = existing != null ? existing
                    : TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), type);
        }

        Object idOf(T row) {
            return new BeanWrapperImpl(row).getPropertyValue(info.getKeyProperty());
        }

        int insert(T row) {
            Object id = idOf(row);
            if (id == null && info.getIdType() != null && info.getIdType().name().equals("ASSIGN_ID")) {
                id = seq.incrementAndGet();
                new BeanWrapperImpl(row).setPropertyValue(info.getKeyProperty(), id);
            }
            rows.put(id, row);
            return 1;
        }

        int updateById(T row) {
            Object id = idOf(row);
            if (id == null || !rows.containsKey(id)) {
                return 0;
            }
            rows.put(id, row);
            return 1;
        }

        int deleteById(Object id) {
            return rows.remove(id) == null ? 0 : 1;
        }

        T selectById(Object id) {
            return rows.get(id);
        }

        List<T> select(Wrapper<T> wrapper) {
            if (wrapper == null) {
                return List.copyOf(rows.values());
            }
            List<Condition> conditions = Condition.parse(wrapper);
            return rows.values().stream().filter(row -> conditions.stream().allMatch(c -> c.matches(this, row)))
                    .collect(Collectors.toList());
        }

        int update(T entity, Wrapper<T> wrapper) {
            if (entity != null) {
                throw new UnsupportedOperationException("InMemoryDb 只支持 update(null, wrapper)");
            }
            List<Assignment> assignments = Assignment.parse(wrapper);
            List<T> matched = select(wrapper);
            for (T row : matched) {
                BeanWrapperImpl bean = new BeanWrapperImpl(row);
                for (Assignment assignment : assignments) {
                    assignment.apply(this, bean);
                }
            }
            return matched.size();
        }

        String property(String column) {
            String bare = column.replace("`", "");
            if (bare.equals(info.getKeyColumn())) {
                return info.getKeyProperty();
            }
            return info.getFieldList().stream()
                    .filter(f -> f.getColumn().replace("`", "").equals(bare))
                    .map(f -> f.getProperty())
                    .findFirst()
                    .orElseThrow(() -> new UnsupportedOperationException("找不到列 " + column));
        }
    }

    // ─── 查询条件 ───────────────────────────────────────────────

    private static final Pattern EQ = Pattern.compile("`?(\\w+)`?\\s*=\\s*#\\{ew\\.paramNameValuePairs\\.(MPGENVAL\\d+)\\}");
    private static final Pattern IN = Pattern.compile("`?(\\w+)`?\\s+IN\\s*\\(([^)]*)\\)");
    private static final Pattern IS_NULL = Pattern.compile("`?(\\w+)`?\\s+IS\\s+NULL");
    private static final Pattern PLACEHOLDER = Pattern.compile("#\\{ew\\.paramNameValuePairs\\.(MPGENVAL\\d+)\\}");

    interface Condition {
        boolean matches(Table<?> table, Object row);

        static List<Condition> parse(Wrapper<?> wrapper) {
            String segment = wrapper.getSqlSegment();
            Map<String, Object> params = wrapper(wrapper).getParamNameValuePairs();
            List<Condition> conditions = new ArrayList<>();
            Matcher in = IN.matcher(segment);
            while (in.find()) {
                List<Object> values = new ArrayList<>();
                Matcher placeholders = PLACEHOLDER.matcher(in.group(2));
                while (placeholders.find()) {
                    values.add(params.get(placeholders.group(1)));
                }
                conditions.add(new InCondition(in.group(1), values));
            }
            Matcher isNull = IS_NULL.matcher(segment);
            while (isNull.find()) {
                conditions.add(new IsNull(isNull.group(1)));
            }
            Matcher eq = EQ.matcher(segment);
            while (eq.find()) {
                conditions.add(new EqCondition(eq.group(1), params.get(eq.group(2))));
            }
            // 以上都没匹配到的占位符说明用到了不支持的条件
            Matcher rest = PLACEHOLDER.matcher(segment);
            int placeholders = 0;
            while (rest.find()) {
                placeholders++;
            }
            if (placeholders != conditions.stream().mapToInt(c -> c instanceof InCondition i ? i.values.size() : 1).sum()) {
                throw new UnsupportedOperationException("InMemoryDb 不支持的查询条件: " + segment);
            }
            return conditions;
        }

        static Object value(Table<?> table, Object row, String column) {
            return new BeanWrapperImpl(row).getPropertyValue(table.property(column));
        }
    }

    record EqCondition(String column, Object expected) implements Condition {
        public boolean matches(Table<?> table, Object row) {
            Object actual = Condition.value(table, row, column);
            // 测试里的实体没有逐个设置 deleted，按未删除处理
            if (actual == null && column.replace("`", "").equals("deleted") && Objects.equals(expected, 0)) {
                return true;
            }
            return Objects.equals(actual, expected);
        }
    }

    record InCondition(String column, List<Object> values) implements Condition {
        public boolean matches(Table<?> table, Object row) {
            return values.contains(Condition.value(table, row, column));
        }
    }

    record IsNull(String column) implements Condition {
        public boolean matches(Table<?> table, Object row) {
            return Condition.value(table, row, column) == null;
        }
    }

    // ─── 列级更新 ───────────────────────────────────────────────

    interface Assignment {
        void apply(Table<?> table, BeanWrapperImpl bean);

        static List<Assignment> parse(Wrapper<?> wrapper) {
            String sqlSet = wrapper(wrapper).getSqlSet();
            Map<String, Object> params = wrapper(wrapper).getParamNameValuePairs();
            List<Assignment> assignments = new ArrayList<>();
            for (String item : splitTopLevel(sqlSet)) {
                int eq = item.indexOf('=');
                String column = item.substring(0, eq).trim();
                String expr = item.substring(eq + 1).trim();
                Matcher placeholder = PLACEHOLDER.matcher(expr);
                if (placeholder.matches()) {
                    assignments.add(new SetValue(column, params.get(placeholder.group(1))));
                } else if (expr.contains("COALESCE(") && placeholder.find()) {
                    // realized_pnl = COALESCE(realized_pnl, 0) - #{...}
                    Object delta = params.get(placeholder.group(1));
                    boolean subtract = expr.indexOf('-') >= 0 && expr.indexOf('-') < placeholder.start();
                    assignments.add(new AddTo(column, subtract ? negate(delta) : delta));
                } else {
                    throw new UnsupportedOperationException("InMemoryDb 不支持的更新表达式: " + item);
                }
            }
            return assignments;
        }

        static Object negate(Object value) {
            return ((java.math.BigDecimal) value).negate();
        }
    }

    record SetValue(String column, Object value) implements Assignment {
        public void apply(Table<?> table, BeanWrapperImpl bean) {
            bean.setPropertyValue(table.property(column), value);
        }
    }

    record AddTo(String column, Object delta) implements Assignment {
        public void apply(Table<?> table, BeanWrapperImpl bean) {
            String property = table.property(column);
            java.math.BigDecimal current = bean.getPropertyValue(property) == null
                    ? java.math.BigDecimal.ZERO : (java.math.BigDecimal) bean.getPropertyValue(property);
            bean.setPropertyValue(property, current.add((java.math.BigDecimal) delta));
        }
    }

    /** 按顶层逗号切分（忽略括号内的逗号） */
    private static List<String> splitTopLevel(String sqlSet) {
        List<String> items = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (char c : sqlSet.toCharArray()) {
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            if (c == ',' && depth == 0) {
                items.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            items.add(current.toString());
        }
        return items;
    }
}
