#!/bin/sh
# A real Docker daemon with something to look at, for the tests of the
# containers: of its own, so that it never touches the containers, images
# and firewall rules of the machine. Needs root, `dockerd` and bash, no
# network: the image is made of this machine's own programs.
#
# Prints the address of its socket once everything runs, and ends with its
# standard input.
set -eu
dir=$(mktemp -d /tmp/oryxis-docker.XXXXXX)
daemon=
finish() {
    trap - EXIT INT TERM
    # Containers outlive a daemon that is killed.
    [ -z "$(docker ps -aq 2>/dev/null)" ] || docker rm -fv $(docker ps -aq) >/dev/null 2>&1 || true
    docker network rm shop_default >/dev/null 2>&1 || true
    [ -z "$daemon" ] || { kill "$daemon"; wait "$daemon" || true; } 2>/dev/null
    rm -rf "$dir"
}
trap finish EXIT INT TERM

export DOCKER_HOST="unix://$dir/docker.sock"
unset DOCKER_CONTEXT
dockerd --data-root "$dir/data" --exec-root "$dir/exec" --pidfile "$dir/pid" -H "$DOCKER_HOST" \
    --bridge=none --iptables=false --ip6tables=false --ip-forward=false >"$dir/log" 2>&1 &
daemon=$!
tries=0
until docker info >/dev/null 2>&1; do
    tries=$((tries + 1))
    if [ "$tries" -gt 300 ] || ! kill -0 "$daemon" 2>/dev/null; then
        cat "$dir/log" >&2
        exit 1
    fi
    sleep 0.1
done

# One image with bash, one without.
mkdir -p "$dir/root/bin" "$dir/root/data"
for program in sh sleep cat date seq; do
    file=$(readlink -f "$(command -v "$program")")
    cp "$file" "$dir/root/bin/$program"
    for library in $(ldd "$file" | grep -o '/[^ ]*'); do
        mkdir -p "$dir/root$(dirname "$library")"
        cp -L "$library" "$dir/root$library"
    done
done
make_image() {
    tar -C "$dir/root" -c . | docker import --change 'ENV PATH=/bin' --change "LABEL name=$1" - "$1" >/dev/null
}
make_image oryxis/plain:1
cp "$(readlink -f "$(command -v bash)")" "$dir/root/bin/bash"
for library in $(ldd "$dir/root/bin/bash" | grep -o '/[^ ]*'); do
    mkdir -p "$dir/root$(dirname "$library")"
    cp -L "$library" "$dir/root$library"
done
make_image oryxis/shell:1
make_image oryxis/unused:2
docker volume create shop_forgotten >/dev/null

# A compose project, without compose.
docker network create shop_default >/dev/null
start() {
    name=$1; shift
    docker run -d --init --name "$name" --label com.docker.compose.project=shop --network shop_default "$@" >/dev/null
}
start shop-db-1 -v shop_db:/data -e POSTGRES_PASSWORD=hunter2 -e POSTGRES_DB=shop --restart always \
    --health-cmd true --health-interval 1s oryxis/plain:1 sh -c '
    say() { echo "$(date -u "+%Y-%m-%d %H:%M:%S.%3N UTC") [$1] $2" >&2; }
    say 1 "LOG:  starting PostgreSQL 17.2 on x86_64-pc-linux-musl"
    say 1 "LOG:  listening on IPv4 address \"0.0.0.0\", port 5432"
    say 1 "LOG:  database system is ready to accept connections"
    sleep 1
    say 71 "ERROR:  duplicate key value violates unique constraint \"orders_pkey\""
    say 71 "DETAIL:  Key (id)=(4711) already exists."
    say 71 "STATEMENT:  INSERT INTO orders (id, total) VALUES (4711, 23.50)"
    exec sleep infinity'
start shop-api-1 -p 127.0.0.1::8000 oryxis/shell:1 sh -c '
    json() { echo "{\"level\":\"$1\",\"time\":\"$(date -u +%FT%TZ)\",\"msg\":\"$2\"}"; }
    json info "connected to shop-db-1:5432"
    json debug "cache warmed in 38 ms"
    echo "java.lang.IllegalStateException: order 4711 is already paid" >&2
    echo "	at com.example.shop.Payments.capture(Payments.java:88)" >&2
    echo "	at com.example.shop.Orders.checkout(Orders.java:41)" >&2
    echo "Caused by: java.net.SocketTimeoutException: Read timed out" >&2
    echo "	... 12 more" >&2
    sleep 1
    json warn "payment provider answered after 2140 ms"
    json error "checkout failed for order 4711"
    while :; do json info "GET /health 200"; sleep 5; done'
start shop-web-1 -p 80 --label com.docker.compose.service=web oryxis/shell:1 sh -c '
    printf "\033[32m/docker-entrypoint.sh: Configuration complete; ready for start up\033[0m\n"
    echo "$(date -u "+%Y/%m/%d %H:%M:%S") [notice] 1#1: start worker processes" >&2
    n=0
    while :; do
        n=$((n + 1))
        echo "172.18.0.1 - - [$(date -u "+%d/%b/%Y:%H:%M:%S +0000")] \"GET /products/$n HTTP/1.1\" 200 5316"
        [ $((n % 4)) -ne 0 ] || echo "$(date -u "+%Y/%m/%d %H:%M:%S") [error] 29#29: *$n upstream timed out while reading response header" >&2
        sleep 1
    done'
docker run -d --name cache --network none oryxis/plain:1 sleep 100000 >/dev/null
docker pause cache >/dev/null
docker run --name backup --network none oryxis/plain:1 sh -c 'echo "FATAL: no space left on device" >&2; exit 3' 2>/dev/null || true

echo "$DOCKER_HOST"
cat >/dev/null
