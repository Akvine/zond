package accuracy;

import java.sql.Connection;
import java.sql.SQLException;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

public final class HolderTransactionManager extends AbstractPlatformTransactionManager {
    private final ConnectionHolder connection;

    public HolderTransactionManager(Connection connection) {
        this.connection = new ConnectionHolder(connection);
    }

    public record Work(ConnectionHolder holder) {
        public ConnectionHolder getConnectionHolder() {
            return holder;
        }
    }

    @Override
    public Object doGetTransaction() {
        return new Work(connection);
    }

    @Override
    public void doBegin(Object transaction, TransactionDefinition definition) {
        Work work = (Work) transaction;
        Connection current = null;
        try {
            current = work.getConnectionHolder().getConnection();
            if (current.getAutoCommit()) {
                current.setAutoCommit(false);
            }
        } catch (SQLException failure) {
            throw new TransactionSystemException("Cannot begin transaction", failure);
        }
    }

    @Override
    public void doCommit(DefaultTransactionStatus status) {
        Work work = (Work) status.getTransaction();
        try {
            work.getConnectionHolder().getConnection().commit();
        } catch (SQLException failure) {
            throw new TransactionSystemException("Cannot commit transaction", failure);
        }
    }

    @Override
    public void doRollback(DefaultTransactionStatus status) {
        Work rollbackWork = (Work) status.getTransaction();
        Connection active = rollbackWork.getConnectionHolder().getConnection();
        try {
            active.rollback();
        } catch (SQLException failure) {
            throw new TransactionSystemException("Cannot roll back transaction", failure);
        }
    }
}
