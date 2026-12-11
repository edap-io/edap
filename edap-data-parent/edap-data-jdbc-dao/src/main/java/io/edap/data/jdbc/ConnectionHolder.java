package io.edap.data.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static io.edap.log.helpers.Util.printError;

public interface ConnectionHolder {

    ThreadLocal<Connection> CONNECTION_LOCAL = new ThreadLocal<>();

    default Connection getConnection() throws SQLException {
        return CONNECTION_LOCAL.get();
    }

    default void setConnection(Connection con) {
        CONNECTION_LOCAL.set(con);
    }

    DataSource getDataSource();

    void setDataSource(DataSource dataSource);

    void releaseConnection() throws SQLException;

    /**
     * 当前 holder 是否处于事务上下文。
     *
     * <ul>
     *   <li>返回 true:session 拿到的 con 是 tx 共享 con,生命周期由 tx manager 负责,
     *       session 不能 close 它(否则会把共享 con 关掉,后续 dao 调用报 "Connection is closed"
     *       —— ESTYLR 2026-09-05 事故根因)</li>
     *   <li>返回 false:session 拿到的 con 是 session 独占的,需要 session 自己 close 归还 ds
     *       (否则 con 泄漏,HikariCP 池逐步涨满 —— ESTYLR 2026-09-06 反馈)</li>
     * </ul>
     *
     * 默认 false —— SimpleConnectionHolder 永远不参与 tx。
     * tx-aware holder (TxConnectionHolder) 覆盖为 {@code TxScope.currentStatus() != null}
     * 且 resource 是 {@code JdbcTransactionResource}。
     */
    default boolean isInTransaction() {
        return false;
    }

    /**
     * 当前事务的<b>语句查询超时</b>（秒）。-1 表示不设超时。
     *
     * <p>由持有者实现的 {@code StatementSession} 在创建 {@link java.sql.Statement} /
     * {@link java.sql.PreparedStatement} 时调 {@code setQueryTimeout} ——
     * 这是 JDBC 协议层唯一能表达"这条 SQL 最多跑多久"的口子。</p>
     *
     * <p>默认 -1：不在事务里（或没有 tx-aware holder）时不设超时。
     * tx-aware holder（{@code TxConnectionHolder}）覆盖为当前事务
     * {@code @Transactional(timeout=)} 的值。</p>
     */
    default int queryTimeoutSeconds() {
        return -1;
    }

    /**
     * 当前 holder 是否持有连接的「所有权」—— 即连接是 holder 自己从数据源取出来的，
     * 用完可以由 holder 关掉。
     *
     * <p>返回 false：连接是外部显式塞进来的（{@code dao.setConnection(con)}），
     * 生命周期归调用方，holder 与 session 都不许关它。</p>
     */
    default boolean isConnectionOwnedByHolder() {
        return true;
    }

    class SimpleConnectionHolder implements ConnectionHolder {

        private Connection currentCon;

        private DataSource ds;

        /**
         * 外部显式设置的连接（非 null 表示连接归调用方，holder 不负责关）。
         */
        private Connection explicitCon;

        @Override
        public DataSource getDataSource() {
            return ds;
        }

        @Override
        public void setDataSource(DataSource dataSource) {
            this.ds = dataSource;
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (explicitCon != null) {
                return explicitCon;
            }
            if ((currentCon == null || currentCon.isClosed()) && ds != null) {
                currentCon = ds.getConnection();
            }
            return currentCon;
        }

        @Override
        public void setConnection(Connection con) {
            this.explicitCon = con;
        }

        @Override
        public boolean isConnectionOwnedByHolder() {
            return explicitCon == null;
        }

        @Override
        public void releaseConnection() throws SQLException {
            // 外部显式设置的连接归调用方，holder 不关
            if (explicitCon != null) {
                return;
            }
            if (this.currentCon != null) {
                this.currentCon.close();
                this.currentCon = null;
            }
        }
    }

}
