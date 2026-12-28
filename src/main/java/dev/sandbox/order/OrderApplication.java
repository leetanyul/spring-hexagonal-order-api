package dev.sandbox.order;

import dev.sandbox.order.application.AuthService;
import dev.sandbox.order.application.OrderService;
import dev.sandbox.order.application.port.in.Authentication;
import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.OrderMetrics;
import dev.sandbox.order.application.port.out.Sessions;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Identity;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@SpringBootApplication
@EnableScheduling
public class OrderApplication {
  public static void main(String[] args) {
    SpringApplication.run(OrderApplication.class, args);
  }

  @Bean
  Checkout checkout(Store store, Gateway gateway, OrderMetrics metrics) {
    return new OrderService(store, gateway, metrics);
  }

  @Bean
  Authentication authentication(Accounts accounts, Sessions sessions) {
    return new AuthService(accounts, sessions);
  }

  @Bean
  @ConditionalOnProperty(name = "orders.demo-enabled", havingValue = "true")
  ApplicationRunner seed(
      Accounts accounts, Checkout checkout, @Value("${orders.demo-password}") String password) {
    return args -> {
      if (password.length() < 12 || password.length() > 128)
        throw new IllegalStateException("DEMO_PASSWORD must be 12-128 characters");
      Identity admin = new Identity(UUID.randomUUID(), Identity.Role.ADMIN);
      if (accounts.create("admin@example.test", admin, accounts.hash(password)))
        checkout.add(admin, "데모 원두 200g", 15000, 100);
      accounts.create(
          "buyer@example.test",
          new Identity(UUID.randomUUID(), Identity.Role.USER),
          accounts.hash(password));
    };
  }

  @Component
  static class Recovery {
    private final Checkout checkout;

    Recovery(Checkout checkout) {
      this.checkout = checkout;
    }

    @Scheduled(fixedDelayString = "${orders.recovery-delay}")
    void reconcile() {
      checkout.recover();
    }
  }
}
