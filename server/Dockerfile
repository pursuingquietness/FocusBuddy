# syntax=docker/dockerfile:1
# 后端镜像示例：只包含应用本身，数据库与模型服务在容器外准备。
# 容器验证需要可用的 Docker 引擎。
FROM maven:3.9-amazoncorretto-21 AS build
WORKDIR /app

# settings 与 POM 未变化时复用依赖预取层，业务源码变化只重跑打包。
COPY server/.mvn/settings.xml /root/.m2/settings.xml
COPY server/pom.xml .
RUN --mount=type=cache,id=focusbuddy-maven-repository,target=/root/.m2/repository,sharing=locked \
    mvn -B -s /root/.m2/settings.xml -DskipTests dependency:go-offline

COPY server/src/main/java ./src/main/java
COPY server/src/main/resources ./src/main/resources
COPY scripts/CheckReleaseJar.java ./scripts/CheckReleaseJar.java

# 构建层失效后仍复用依赖缓存；保留联网补齐预取未覆盖的插件依赖。
RUN --mount=type=cache,id=focusbuddy-maven-repository,target=/root/.m2/repository,sharing=locked \
    mvn -B -s /root/.m2/settings.xml -DskipTests clean package \
    && java scripts/CheckReleaseJar.java target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar

FROM maven:3.9-amazoncorretto-21
WORKDIR /app
COPY --from=build /app/target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar ./target/

EXPOSE 8123

# 运行时用环境变量覆盖，无需重新构建：SPRING_PROFILES_ACTIVE、JAVA_OPTS、PGVECTOR_*、DASHSCOPE_API_KEY。
# 仓库中的外置 server/config/application-local.yml 不会进入镜像；容器里只依赖环境变量或挂载的配置。
ENV SPRING_PROFILES_ACTIVE=prod
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar"]
