package com.travelrewards.rewards.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** OpenAPI metadata and the two bearer schemes (user tokens for /api, service tokens for /internal). */
@Configuration
public class OpenApiConfig {

    @Bean
    OpenAPI rewardsOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Rewards service API")
                        .version("v1")
                        .description("Simulated travel-card rewards: coin wallet, lots, ledger statement, card "
                                + "transactions, and coin reservations for the booking saga. All money, cards and "
                                + "coins are simulated. Amounts: coins are whole numbers; card amounts are integer paise. "
                                + "JSON is snake_case. Errors are RFC 7807 problem+json with an error_code."))
                .components(new Components()
                        .addSecuritySchemes("user-jwt", new SecurityScheme().type(SecurityScheme.Type.HTTP)
                                .scheme("bearer").bearerFormat("JWT")
                                .description("Access token from POST /api/auth/login (RS256, 15 min)"))
                        .addSecuritySchemes("service-jwt", new SecurityScheme().type(SecurityScheme.Type.HTTP)
                                .scheme("bearer").bearerFormat("JWT")
                                .description("Service token signed with the service key, scope rewards:reserve")));
    }
}
