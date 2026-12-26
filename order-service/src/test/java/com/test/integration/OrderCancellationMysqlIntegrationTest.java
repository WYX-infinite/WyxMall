package com.test.integration;

import com.test.mapper.OrderMasterMapper;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用本机真实 MySQL 验证订单取消条件更新。
 * 默认不运行。只有显式设置 RUN_MYSQL_IT=true 时才执行。
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_IT", matches = "true")
class OrderCancellationMysqlIntegrationTest {

    private static final String JDBC_URL =
            "jdbc:mysql://127.0.0.1:3306/uushop"
                    + "?serverTimezone=Asia/Shanghai"
                    + "&useUnicode=true"
                    + "&characterEncoding=utf-8"
                    + "&useSSL=false"
                    + "&allowPublicKeyRetrieval=true";
    private static PooledDataSource dataSource;
    private static SqlSessionFactory sqlSessionFactory;
    private String targetOrderId;
    private String controlOrderId;
    private String testMarker;
    private int buyerId;

    @BeforeAll
    static void initializeMyBatis() {
        String password = System.getenv("MYSQL_PASSWORD");
        assertNotNull(password, "运行真实 MySQL 测试前必须设置 MYSQL_PASSWORD");
        assertFalse(password.isEmpty(), "MYSQL_PASSWORD 不能为空");
        dataSource = new PooledDataSource("com.mysql.cj.jdbc.Driver", JDBC_URL, "root", password);
        Environment environment = new Environment("mysql-integration-test", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        // 注册真实 Mapper，MyBatis 会在这里解析 @Update 动态 SQL
        configuration.addMapper(OrderMasterMapper.class);
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @BeforeEach
    void insertIsolatedTestOrders() throws Exception {
        targetOrderId = UUID.randomUUID().toString().replace("-", "");
        controlOrderId = UUID.randomUUID().toString().replace("-", "");
        testMarker = "IT_CANCEL_" + targetOrderId.substring(0, 8);
        // 使用较大的随机正整数，避免与正常买家 ID 混淆
        buyerId = 1_500_000_000 + Math.abs(targetOrderId.hashCode() % 100_000_000);
        insertOrder(targetOrderId, buyerId, testMarker);
        insertOrder(controlOrderId, buyerId, testMarker);
    }

    @AfterEach
    void deleteOnlyCurrentTestOrders() throws Exception {
        // order_id 是主键，同时增加 buyer_name 作为二次保护
        deleteTestOrder(targetOrderId, testMarker);
        deleteTestOrder(controlOrderId, testMarker);
        assertEquals(0, countTestOrder(targetOrderId, testMarker), "目标测试订单清理失败");
        assertEquals(0, countTestOrder(controlOrderId, testMarker), "对照测试订单清理失败");
    }

    @AfterAll
    static void closeConnections() {
        if (dataSource != null) {
            dataSource.forceCloseAll();
        }
    }

    /**
     * 两个线程同时取消同一订单：
     * 只能一个返回 1，另一个必须返回 0。
     */
    @Test
    void concurrentCancellationHasExactlyOneWinner() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<Integer> first = executor.submit(() -> executeCancellation(targetOrderId, buyerId, ready, start));
            Future<Integer> second = executor.submit(() -> executeCancellation(targetOrderId, buyerId, ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS), "两个并发线程没有及时准备完成");
            // 尽可能让两个线程同时执行 UPDATE
            start.countDown();
            List<Integer> affectedRows = Arrays.asList(
                    first.get(10, TimeUnit.SECONDS),
                    second.get(10, TimeUnit.SECONDS)
            );

            Collections.sort(affectedRows);
            assertEquals(Arrays.asList(0, 1), affectedRows, "两个请求中必须只有一个取得取消资格");
            assertEquals(2, readOrderStatus(targetOrderId), "目标订单最终应为已取消");
            assertEquals(0, readOrderStatus(controlOrderId), "其他订单不能被修改");
        } finally {
            // 即使测试提前失败，也释放等待中的线程
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "并发测试线程未正常结束");
        }
    }

    /**
     * 买家 ID 不匹配时不能取消订单。
     */
    @Test
    void buyerCannotCancelAnotherBuyersOrder() {
        int affectedRows;
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            OrderMasterMapper mapper = session.getMapper(OrderMasterMapper.class);
            affectedRows = mapper.cancelIfPending(targetOrderId, buyerId + 1);
        }
        assertEquals(0, affectedRows, "buyerId 不匹配时不能更新订单");
        assertEquals(0, readOrderStatus(targetOrderId), "buyerId 不匹配时订单状态必须保持不变");
    }

    /**
     * 卖家传入 null buyerId 时，只取消指定订单。
     */
    @Test
    void sellerCancellationOnlyUpdatesSelectedOrder() {
        int affectedRows;
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            OrderMasterMapper mapper = session.getMapper(OrderMasterMapper.class);
            affectedRows = mapper.cancelIfPending(targetOrderId, null);
        }
        assertEquals(1, affectedRows, "卖家应成功取消目标订单");
        assertEquals(2, readOrderStatus(targetOrderId), "目标订单最终应为已取消");
        assertEquals(0, readOrderStatus(controlOrderId), "对照订单不能被卖家取消操作影响");
    }

    private int executeCancellation(String orderId, Integer expectedBuyerId, CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("等待并发开始信号超时");
        }
        // 每个线程使用独立 SqlSession 和独立数据库连接
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            OrderMasterMapper mapper = session.getMapper(OrderMasterMapper.class);
            return mapper.cancelIfPending(orderId, expectedBuyerId);
        }
    }

    private void insertOrder(String orderId, int expectedBuyerId, String marker) throws Exception {
        String sql = "INSERT INTO order_master "
                        + "(order_id, buyer_name, buyer_phone, "
                        + "buyer_address, buyer_openid, order_amount, "
                        + "order_status, pay_status) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0, 0)";

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, orderId);
            statement.setString(2, marker);
            statement.setString(3, "13000000000");
            statement.setString(4, marker);
            statement.setInt(5, expectedBuyerId);
            statement.setBigDecimal(6, new BigDecimal("0.01"));
            assertEquals(1, statement.executeUpdate(), "测试订单插入失败");
        }
    }

    private int readOrderStatus(String orderId) {
        String sql = "SELECT order_status FROM order_master WHERE order_id = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, orderId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next(), "没有找到测试订单：" + orderId);
                return resultSet.getInt("order_status");
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取订单状态失败：" + orderId, e);
        }
    }

    private void deleteTestOrder(String orderId, String marker) throws Exception {
        if (orderId == null || marker == null) return;
        String sql = "DELETE FROM order_master WHERE order_id = ? AND buyer_name = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, orderId);
            statement.setString(2, marker);
            int affectedRows = statement.executeUpdate();
            assertTrue(affectedRows == 0 || affectedRows == 1, "测试清理影响了超过一行数据");
        }
    }

    private int countTestOrder(String orderId, String marker) throws Exception {
        if (orderId == null || marker == null) return 0;
        String sql = "SELECT COUNT(*) FROM order_master WHERE order_id = ? AND buyer_name = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, orderId);
            statement.setString(2, marker);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next());
                return resultSet.getInt(1);
            }
        }
    }
}