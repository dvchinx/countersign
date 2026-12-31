package io.github.dvchinx.countersign.springai.security;

import io.github.dvchinx.countersign.core.spi.PrincipalResolver;
import io.github.dvchinx.countersign.test.PrincipalResolverContract;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class SpringSecurityPrincipalResolverContractTest extends PrincipalResolverContract {

    private final SpringSecurityPrincipalResolver resolver = new SpringSecurityPrincipalResolver();

    @Override
    protected PrincipalResolver resolver() {
        return resolver;
    }

    @Override
    protected void runAs(@Nullable String principal, Runnable body) {
        try {
            if (principal == null) {
                SecurityContextHolder.clearContext();
            } else {
                SecurityContextHolder.getContext().setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
            }
            body.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
