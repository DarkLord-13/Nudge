CREATE TABLE dashboard_users (
    email varchar(254) PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenants(id),
    password_hash varchar(100) NOT NULL
);

CREATE INDEX dashboard_users_tenant_idx ON dashboard_users (tenant_id);
