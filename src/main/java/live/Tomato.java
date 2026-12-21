package live;

import static org.springframework.http.HttpStatus.*;

import java.time.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.context.annotation.*;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import com.fasterxml.jackson.databind.JsonMappingException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@EnableScheduling
@io.swagger.v3.oas.annotations.security.SecurityScheme(
    name = "jwt",
    type = io.swagger.v3.oas.annotations.enums.SecuritySchemeType.HTTP,
    scheme = "bearer")
@io.swagger.v3.oas.annotations.OpenAPIDefinition(
    security = @io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "jwt"))
public class Tomato {
  public static void main(String[] args) {
    SpringApplication.run(Tomato.class, args);
  }

  @Bean
  SecretKeySpec key(@Value("${JWT_SECRET}") String s) {
    if (s.length() < 32) throw new IllegalArgumentException("JWT_SECRET needs 32+ characters");
    return new SecretKeySpec(s.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256");
  }

  @Bean
  JwtDecoder decoder(SecretKeySpec key) {
    var decoder = NimbusJwtDecoder.withSecretKey(key).build();
    var roles = Set.of("customer", "restaurant", "rider", "admin");
    OAuth2TokenValidator<Jwt> requiredClaims = jwt -> {
      if (jwt.getClaims().get("sub") instanceof String subject && !subject.isBlank()
          && jwt.getClaims().get("role") instanceof String role && roles.contains(role)
          && jwt.getExpiresAt() != null && jwt.getExpiresAt().isAfter(Instant.now()))
        return OAuth2TokenValidatorResult.success();
      return OAuth2TokenValidatorResult.failure(
          new OAuth2Error("invalid_token", "Invalid required claims", null));
    };
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
        JwtValidators.createDefault(), requiredClaims));
    return decoder;
  }

  @Bean
  SecurityFilterChain security(HttpSecurity h) throws Exception {
    org.springframework.security.web.AuthenticationEntryPoint unauthorized =
        (req, res, e) -> {
          res.setStatus(401);
          res.setContentType("application/json");
          res.getWriter().write("{\"error\":\"Invalid or missing token\"}");
        };
    return h.csrf(c -> c.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            a ->
                a.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC)
                    .permitAll()
                    .requestMatchers("/api/eval/actors", "/api/payments/webhook")
                    .permitAll()
                    .requestMatchers("/api/**")
                    .authenticated()
                    .anyRequest()
                    .permitAll())
        .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized))
        .oauth2ResourceServer(o -> o.jwt(j -> {}).authenticationEntryPoint(unauthorized))
        .build();
  }

  static Jwt user() {
    return (Jwt) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
  }

  static boolean role(String name) {
    return name.equals(user().getClaimAsString("role"));
  }

  static void check(boolean ok, HttpStatus status, String reason) {
    if (!ok) throw new ResponseStatusException(status, reason);
  }

  static void allow(boolean ok) {
    check(ok || role("admin"), FORBIDDEN, "Access denied");
  }

  static String id() {
    return UUID.randomUUID().toString();
  }

  static double now() {
    return System.currentTimeMillis() / 1000.;
  }
}

@RestControllerAdvice
class Errors {
  private static String field(String name) {
    return com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy.INSTANCE
        .translate(name);
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<?> validation(MethodArgumentNotValidException ex) {
    var fields = new TreeMap<String, String>();
    ex.getBindingResult().getFieldErrors().forEach(e ->
        fields.putIfAbsent(field(e.getField()), Objects.toString(e.getDefaultMessage(), "Invalid value")));
    return ResponseEntity.badRequest().body(Map.of("error", "Validation failed", "fields", fields));
  }

  @ExceptionHandler(MissingRequestHeaderException.class)
  ResponseEntity<?> missingHeader(MissingRequestHeaderException ex) {
    return ResponseEntity.badRequest().body(Map.of("error", "Missing required header",
        "fields", Map.of(ex.getHeaderName(), "Required")));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<?> unreadable(HttpMessageNotReadableException ex) {
    if (ex.getCause() instanceof JsonMappingException mapping && !mapping.getPath().isEmpty()) {
      String path = mapping.getPath().stream().map(ref ->
          ref.getFieldName() == null ? "body" : field(ref.getFieldName()))
          .collect(java.util.stream.Collectors.joining("."));
      String message = switch (path) {
        case "total", "amount" -> "Use a positive integer in minor currency units";
        case "status" -> "Unknown order status";
        default -> "Invalid value or type";
      };
      return ResponseEntity.badRequest().body(Map.of("error", "Invalid request", "fields", Map.of(path, message)));
    }
    return ResponseEntity.badRequest().body(Map.of("error", "Missing or malformed JSON body"));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<?> error(Exception e) {
    var status =
        e instanceof ErrorResponse r
            ? r.getStatusCode()
            : e instanceof IllegalArgumentException ? BAD_REQUEST : INTERNAL_SERVER_ERROR;
    if (status.is5xxServerError())
      org.slf4j.LoggerFactory.getLogger(Errors.class).error("Request failed", e);
    return ResponseEntity.status(status)
        .body(
            Map.of(
                "error",
                e instanceof ResponseStatusException r
                    ? r.getReason()
                    : HttpStatus.valueOf(status.value()).getReasonPhrase()));
  }
}
