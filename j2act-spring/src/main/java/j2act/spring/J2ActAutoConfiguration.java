package j2act.spring;

import java.util.concurrent.Executor;

import javax.sql.DataSource;

import jakarta.servlet.ServletContext;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import j2act.J2Act;
import j2act.JsonBinding;
import j2act.PageResolver;
import j2act.RetainedStateStorage;
import j2act.BrowserScoped;
import j2act.TabScoped;
import j2act.jdbc.JdbcRetainedStateStorage;

/**
 * Mounts j2act on Spring Boot 3+ when the app declares a PageResolver bean (e.g. Routes.routes(...)).
 * DI goes through autowireBean, so @Autowired, @Inject and @PersistenceContext work in
 * components; lanes and query runs use the app's task executor (ADR 0004, 0017). Retained State
 * goes to a RetainedStateStorage bean if there is one, and with j2act-retained-jdbc on the
 * classpath to the app's DataSource (ADR 0026). @TabScoped and @BrowserScoped stores are beans
 * in the j2act-tab and j2act-browser scopes, which component scanning finds in the app's
 * packages (ADR 0030).
 */
@AutoConfiguration(afterName = {
  // Boot 3, then Boot 4, which moved it.
  "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
  "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(PageResolver.class)
public class J2ActAutoConfiguration {

  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean
  public J2Act j2Act(
    PageResolver resolver,
    AutowireCapableBeanFactory beans,
    ObjectProvider<ServletContext> servletContext,
    @Qualifier("applicationTaskExecutor") ObjectProvider<Executor> taskExecutor,
    ObjectProvider<J2ActCustomizer> customizers,
    ObjectProvider<J2ActIdentity> identity,
    ObjectProvider<JsonBinding> json,
    ObjectProvider<RetainedStateStorage> retainedStorage,
    ListableBeanFactory beanFactory,
    org.springframework.core.env.Environment env
  ) {
    ServletContext context = servletContext.getIfAvailable();
    J2Act.Builder builder = J2Act.builder(resolver)
      .withMembersInjector(beans::autowireBean)
      .withStoreLookup(beanFactory::getBean)
      .withContextPath(context == null ? "" : context.getContextPath());
    Executor executor = taskExecutor.getIfAvailable();
    if (executor != null && cannotUse(executor)) {
      // j2act hands the executor tasks from its own threads: one that makes them wait for room could wait for itself.
      LOG.log(System.Logger.Level.INFO, "j2act runs on its own pool: Spring's task executor makes its caller wait"
        + " when busy (a concurrency limit, or a pool that runs a task on its caller) or discards tasks, and j2act"
        + " needs one that refuses them instead (ADR 0037)");
    } else if (executor != null) {
      // The share belongs to Spring's executor: a customizer handing over another one gets that one's (ADR 0037).
      builder.withExecutor(executor, blockingShare(executor));
    }
    identity.ifAvailable(builder::withIdentity);
    retainedStorage.ifAvailable(builder::withRetainedStateStorage);
    // The checks that keep shared stores ready for several servers (ADR 0037); unset, j2act decides by the classes.
    String checks = env.getProperty("j2act.shared-store-checks");
    if (checks != null) {
      builder.withSharedStoreChecks(Boolean.parseBoolean(checks.trim()));
    }
    JsonBinding binding = json.getIfAvailable(() -> JacksonBinding.find(beanFactory, getClass().getClassLoader()));
    if (binding != null) {
      builder.withJson(binding);
    }
    customizers.orderedStream().forEach(c -> c.customize(builder));
    return builder.build();
  }

  private static final System.Logger LOG = System.getLogger("j2act.spring");

  /**
   * Whether j2act cannot use executor (ADR 0037): a SimpleAsyncTaskExecutor with a concurrency limit blocks its caller
   * until a task ends, and a pool whose rejection policy is not a refusal (AbortPolicy) runs a task on its caller, or
   * discards it with nothing hearing of it, whether it is Spring's ThreadPoolTaskExecutor or a plain ThreadPoolExecutor.
   */
  static boolean cannotUse(Executor executor) {
    if (executor instanceof org.springframework.core.task.SimpleAsyncTaskExecutor) {
      return ((org.springframework.core.task.SimpleAsyncTaskExecutor) executor).isThrottleActive();
    }
    java.util.concurrent.ThreadPoolExecutor pool = null;
    if (executor instanceof org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor) {
      try {
        pool = ((org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor) executor).getThreadPoolExecutor();
      } catch (IllegalStateException notStarted) {
        return false; // Its policy is set when it starts, AbortPolicy unless the app sets another.
      }
    } else if (executor instanceof java.util.concurrent.ThreadPoolExecutor) {
      pool = (java.util.concurrent.ThreadPoolExecutor) executor;
    }
    return pool != null
      && !(pool.getRejectedExecutionHandler() instanceof java.util.concurrent.ThreadPoolExecutor.AbortPolicy);
  }

  /**
   * How much of Spring's task executor blocking work may use (ADR 0037): three quarters of the threads it is sure to
   * run, so a quarter is always there for rendering, and no limit for one that starts a thread per task with no limit,
   * such as Boot's with virtual threads; 0 when j2act cannot tell.
   */
  static int blockingShare(Executor executor) {
    if (executor instanceof org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor) {
      org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor pool =
        (org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor) executor;
      // Threads past the core start only when the queue refuses a task: with any room in it, a render waits behind
      // blocking work holding every core thread. A queue that hands tasks over grows the pool to its maximum. The
      // queue itself says which, as a subclass may make its own (createQueue); before the pool starts, its capacity.
      boolean handsOver;
      try {
        handsOver = pool.getThreadPoolExecutor().getQueue() instanceof java.util.concurrent.SynchronousQueue;
      } catch (IllegalStateException notStarted) {
        handsOver = pool.getQueueCapacity() <= 0;
      }
      return threeQuarters(handsOver ? pool.getMaxPoolSize() : pool.getCorePoolSize());
    }
    if (executor instanceof org.springframework.core.task.SimpleAsyncTaskExecutor) {
      // A thread per task. One with a limit makes its caller wait, which j2act cannot use (cannotUse).
      return ((org.springframework.core.task.SimpleAsyncTaskExecutor) executor).isThrottleActive() ? 0
        : Integer.MAX_VALUE;
    }
    return 0;
  }

  /** Three quarters of threads, at least 1, without overflowing for a pool of a billion threads. */
  static int threeQuarters(int threads) {
    return (int) Math.max(1, threads * 3L / 4);
  }

  /** The scopes @TabScoped and @BrowserScoped name: one store bean per tab, or per browser (ADR 0030). */
  @Bean
  static BeanFactoryPostProcessor j2ActStoreScopes() {
    return factory -> {
      factory.registerScope(TabScoped.SPRING_SCOPE, new StoreBeanScope(TabScoped.class));
      factory.registerScope(BrowserScoped.SPRING_SCOPE, new StoreBeanScope(BrowserScoped.class));
    };
  }

  /**
   * Snapshots go to the app's own DataSource, so its credentials stay in Spring's configuration.
   * The table comes from j2act/jdbc/schema-<database>.sql through the app's migrations. Declare a
   * RetainedStateStorage bean instead for another DataSource or table.
   */
  @Configuration(proxyBeanMethods = false)
  @ConditionalOnClass(JdbcRetainedStateStorage.class)
  @ConditionalOnSingleCandidate(DataSource.class)
  static class RetainedJdbc {

    @Bean
    @ConditionalOnMissingBean
    RetainedStateStorage j2ActRetainedStateStorage(DataSource dataSource) {
      return JdbcRetainedStateStorage.of(dataSource);
    }
  }

  @Bean
  public J2ActHandlerMapping j2ActHandlerMapping(J2Act j2Act, PageResolver resolver) {
    return new J2ActHandlerMapping(j2Act, resolver);
  }

  @Bean
  public J2ActSocketHandler j2ActSocketHandler(J2Act j2Act) {
    return new J2ActSocketHandler(j2Act);
  }

  /** Same-origin only: Spring's default origin check stays on (ADR 0008). */
  @Configuration(proxyBeanMethods = false)
  @EnableWebSocket
  static class Sockets implements WebSocketConfigurer {

    private final J2ActSocketHandler handler;

    Sockets(J2ActSocketHandler handler) {
      this.handler = handler;
    }

    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
      registry.addHandler(handler, "/_j2act/ws");
    }
  }
}
