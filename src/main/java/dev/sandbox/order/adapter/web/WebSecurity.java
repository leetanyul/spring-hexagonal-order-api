package dev.sandbox.order.adapter.web;

import dev.sandbox.order.adapter.observability.OrderTracing;
import dev.sandbox.order.application.port.in.Authentication;
import dev.sandbox.order.domain.Failure;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class WebSecurity {
  @Bean
  OpenAPI contract() {
    return new OpenAPI()
        .info(
            new Info()
                .title("주문 및 결제 API")
                .version("v1")
                .description("로그인 후 accessToken 값만 Authorize에 붙여 넣으세요. 모든 금액은 원 단위입니다."))
        .components(
            new Components()
                .addSecuritySchemes(
                    "bearer",
                    new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")))
        .addSecurityItem(new SecurityRequirement().addList("bearer"));
  }

  @Bean
  SecurityFilterChain security(HttpSecurity http, Authentication auth, Problems errors)
      throws Exception {
    return http.csrf(csrf -> csrf.disable())
        .requestCache(cache -> cache.disable())
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            handlers ->
                handlers
                    .authenticationEntryPoint(
                        (req, res, err) -> errors.write(res, Failure.Code.INVALID_CREDENTIALS))
                    .accessDeniedHandler(
                        (req, res, err) -> errors.write(res, Failure.Code.FORBIDDEN)))
        .authorizeHttpRequests(
            routes ->
                routes
                    .requestMatchers(
                        HttpMethod.GET,
                        "/actuator/health",
                        "/swagger-ui.html",
                        "/swagger-ui/**",
                        "/v3/api-docs",
                        "/v3/api-docs/**")
                    .permitAll()
                    .requestMatchers(
                        HttpMethod.POST,
                        "/api/v1/users",
                        "/api/v1/sessions",
                        "/api/v1/sessions/refresh")
                    .permitAll()
                    .requestMatchers(
                        HttpMethod.POST, "/api/v1/products", "/api/v1/orders/*/recovery-attempts")
                    .hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/api/v1/recovery-reviews")
                    .hasRole("ADMIN")
                    .requestMatchers("/api/v1/**")
                    .authenticated()
                    .anyRequest()
                    .denyAll())
        .addFilterBefore(new BearerFilter(auth, errors), UsernamePasswordAuthenticationFilter.class)
        .build();
  }

  static class BearerFilter extends OncePerRequestFilter {
    private final Authentication auth;
    private final Problems errors;

    BearerFilter(Authentication auth, Problems errors) {
      this.auth = auth;
      this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
      String path = request.getServletPath();
      return "POST".equals(request.getMethod())
          && List.of("/api/v1/users", "/api/v1/sessions", "/api/v1/sessions/refresh")
              .contains(path);
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws IOException, ServletException {
      String header = request.getHeader("Authorization");
      if (header != null && header.startsWith("Bearer ")) {
        try {
          var principal = auth.verify(header.substring(7));
          var role = new SimpleGrantedAuthority("ROLE_" + principal.identity().role().name());
          SecurityContextHolder.getContext()
              .setAuthentication(
                  new UsernamePasswordAuthenticationToken(principal, null, List.of(role)));
        } catch (Failure error) {
          errors.write(response, error.code());
          return;
        } catch (DataAccessException unavailable) {
          OrderTracing.error(unavailable);
          errors.write(response, Failure.Code.UNAVAILABLE);
          return;
        }
      }
      chain.doFilter(request, response);
    }
  }
}
