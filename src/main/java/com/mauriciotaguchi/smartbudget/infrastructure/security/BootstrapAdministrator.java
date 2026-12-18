package com.mauriciotaguchi.smartbudget.infrastructure.security;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

@Component
@Lazy(false)
public class BootstrapAdministrator implements SmartInitializingSingleton {
    private final PrincipalAdministrationService administration;
    private final String token;
    private final String username;

    public BootstrapAdministrator(PrincipalAdministrationService administration,
            @Value("${app.security.bootstrap-admin-token:}") String token,
            @Value("${app.security.bootstrap-admin-username:bootstrap-admin}") String username) {
        this.administration = administration;
        this.token = token;
        this.username = username;
    }

    // Finish the bootstrap transaction before the embedded server accepts requests.
    @Override
    public void afterSingletonsInstantiated() {
        administration.bootstrap(token, username);
    }
}
