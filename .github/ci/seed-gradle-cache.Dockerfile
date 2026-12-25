# Fills the Gradle cache mount that the example Dockerfiles share with downloads the runner restored.
FROM eclipse-temurin:21-jdk@sha256:5d90b26c0784ccf55af55f97cbcf7f3969c66a06299c93bdc72649219942a48f
RUN --mount=type=bind,from=modules,target=/modules \
    --mount=type=bind,from=wrapper,target=/wrapper \
    --mount=type=cache,target=/root/.gradle \
    mkdir -p /root/.gradle/caches/modules-2 /root/.gradle/wrapper \
    && cp -R /modules/. /root/.gradle/caches/modules-2/ \
    && cp -R /wrapper/. /root/.gradle/wrapper/
# The cache mount belongs to root. The resulting image is not used, so it does not keep that user.
USER 1000:1000
