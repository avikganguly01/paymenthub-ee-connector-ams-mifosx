package org.mifos.connector.ams.tenant;

import java.util.Objects;

public class CachedTenantAuth {

    private String token;

    public CachedTenantAuth(String token) {
        this.token = token;
    }

    public String getToken() {
        return token;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        CachedTenantAuth that = (CachedTenantAuth) o;
        return Objects.equals(token, that.token);
    }

    @Override
    public int hashCode() {
        return Objects.hash(token);
    }
}
