package org.ontograph.bolt;

import org.neo4j.logging.*;
import org.neo4j.logging.log4j.LoggerTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * 将官方模块日志接入应用现有 SLF4J，保留异常与级别，不启用独立日志目录或吞掉内部错误。
 */
final class BoltLogProvider implements InternalLogProvider {
    @Override
    public InternalLog getLog(Class<?> type) {
        return new Bridge(LoggerFactory.getLogger(type));
    }

    @Override
    public InternalLog getLog(String name) {
        return new Bridge(LoggerFactory.getLogger(name));
    }

    @Override
    public InternalLog getLog(LoggerTarget target) {
        return getLog(target.toString());
    }

    private record Bridge(Logger logger) implements InternalLog {
        private String format(String pattern, Object[] values) {
            try {
                return String.format(Locale.ROOT, pattern, values);
            } catch (IllegalArgumentException error) {
                return pattern;
            }
        }

        @Override
        public boolean isDebugEnabled() {
            return logger.isDebugEnabled();
        }

        @Override
        public boolean isInfoEnabled() {
            return logger.isInfoEnabled();
        }

        @Override
        public boolean isWarnEnabled() {
            return logger.isWarnEnabled();
        }

        @Override
        public boolean isErrorEnabled() {
            return logger.isErrorEnabled();
        }

        @Override
        public void debug(String s) {
            logger.debug(s);
        }

        @Override
        public void debug(String s, Throwable e) {
            logger.debug(s, e);
        }

        @Override
        public void debug(String s, Object... a) {
            if (isDebugEnabled()) logger.debug(format(s, a));
        }

        @Override
        public void info(String s) {
            logger.info(s);
        }

        @Override
        public void info(String s, Throwable e) {
            logger.info(s, e);
        }

        @Override
        public void info(String s, Object... a) {
            if (isInfoEnabled()) logger.info(format(s, a));
        }

        @Override
        public void warn(String s) {
            logger.warn(s);
        }

        @Override
        public void warn(String s, Throwable e) {
            logger.warn(s, e);
        }

        @Override
        public void warn(String s, Object... a) {
            if (isWarnEnabled()) logger.warn(format(s, a));
        }

        @Override
        public void error(String s) {
            logger.error(s);
        }

        @Override
        public void error(String s, Throwable e) {
            logger.error(s, e);
        }

        @Override
        public void error(String s, Object... a) {
            if (isErrorEnabled()) logger.error(format(s, a));
        }

        @Override
        public void debug(Neo4jLogMessage m) {
            if (isDebugEnabled()) logger.debug(m.getFormattedMessage(), m.getThrowable());
        }

        @Override
        public void info(Neo4jLogMessage m) {
            if (isInfoEnabled()) logger.info(m.getFormattedMessage(), m.getThrowable());
        }

        @Override
        public void warn(Neo4jLogMessage m) {
            if (isWarnEnabled()) logger.warn(m.getFormattedMessage(), m.getThrowable());
        }

        @Override
        public void error(Neo4jLogMessage m) {
            if (isErrorEnabled()) logger.error(m.getFormattedMessage(), m.getThrowable());
        }

        @Override
        public void error(Neo4jLogMessage m, Throwable e) {
            logger.error(m.getFormattedMessage(), e);
        }
    }
}
