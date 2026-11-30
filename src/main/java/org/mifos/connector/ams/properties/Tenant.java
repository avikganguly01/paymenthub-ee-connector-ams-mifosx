package org.mifos.connector.ams.properties;

public class Tenant {

    private String name;
    private String user;
    private String password;
    private String authtype;
    private String fspId;
    /**
     * A closed-loop bank pays only its own customers: a payee who isn't one is refused, not sent through the switch
     * (PHEE-488; Gazelle's redbank).
     */
    private boolean closedLoop;
    /** The tenant's time zone in Fineract (e.g. Australia/Adelaide): the on-us transfer is dated in it. */
    private String timezone;

    public Tenant() {}

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getAuthtype() {
        return authtype;
    }

    public void setAuthtype(String authtype) {
        this.authtype = authtype;
    }

    public String getFspId() {
        return fspId;
    }

    public void setFspId(String fspId) {
        this.fspId = fspId;
    }

    public boolean isClosedLoop() {
        return closedLoop;
    }

    public void setClosedLoop(boolean closedLoop) {
        this.closedLoop = closedLoop;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }
}
