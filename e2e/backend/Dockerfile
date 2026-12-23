# The pinned Purpur server files, fetched and patched once instead of by every scenario.
# The harness copies /server-files into each backend's empty data directory; the backend
# itself still runs the stock image, which verifies these files and generates a new world.
ARG BACKEND_IMAGE
FROM ${BACKEND_IMAGE}

ARG MINECRAFT_VERSION
ARG PURPUR_BUILD
WORKDIR /server-files
RUN mc-image-helper install-purpur --output-directory=/server-files \
        --version="${MINECRAFT_VERSION}" --build="${PURPUR_BUILD}" \
    && java -Dpaperclip.patchonly=true -jar "purpur-${MINECRAFT_VERSION}-${PURPUR_BUILD}.jar"
