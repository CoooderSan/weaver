package io.ecochain.weaver.platform.application;

public final class ResourceNotFoundException extends RuntimeException {
    public ResourceNotFoundException(String resource) { super(resource + " was not found"); }
}
