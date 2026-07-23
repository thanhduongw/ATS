package iuh.fit.se.masterdata.event;

public record TenantActivatedEvent(Long tenantId, String tenantCode) {}