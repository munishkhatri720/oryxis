# Runs on the server, read by `sh` from its standard input: the login shell
# never sees any of it. `share.rs` sets the arguments before it, quoted.
#
# A share is a directory of its own under ~/.oryxis-shares: what is shared,
# when it ends, the link and the process. What ends it is `watch.sh`, which
# stays behind on the server and asks nobody.

umask 077
base="${HOME:?}/.oryxis-shares"

# The first line of a file, or nothing.
first() {
    text=
    [ -r "$1" ] && IFS= read -r text < "$1"
    printf '%s' "$text" | cut -c1-300
}

number() {
    case $1 in '' | *[!0-9]*) return 1 ;; esac
}

named() {
    case $1 in *[!0-9a-f]*) return 1 ;; ????????????????) return 0 ;; esac
    return 1
}

fail() {
    echo "failed $1"
    exit 0
}

# The part that `watch.sh` needs too.
shared='
# Is process $1 the cloudflared of the share in $2? A number alone says
# nothing: the server may have given it to somebody else since.
ours() {
    case $1 in "" | *[!0-9]*) return 1 ;; esac
    [ "$1" -gt 1 ] || return 1
    if [ -d /proc/self ]; then
        line=$({ tr "\000" " " < "/proc/$1/cmdline"; } 2>/dev/null)
    else
        line=$(ps -ww -p "$1" -o args= 2>/dev/null)
    fi
    case $line in *"$2/none.yml"*) return 0 ;; esac
    return 1
}

# End process $1 of the share in $2, and see that it did end.
finish() {
    ours "$1" "$2" || return 0
    kill -TERM "$1" 2>/dev/null
    tries=0
    while ours "$1" "$2"; do
        tries=$((tries + 1))
        [ $tries -eq 25 ] && kill -KILL "$1" 2>/dev/null
        [ $tries -gt 50 ] && return 1
        sleep 0.2 2>/dev/null || sleep 1
    done
    return 0
}

# Remove the directory of a share, by the names of what is ever in it.
clear_away() {
    for name in started end end.new target header insecure none.yml watch.sh pid log link link.new over; do
        rm -f "${1:?}/$name"
    done
    rmdir "${1:?}"
}
'
eval "$shared"

base_is_safe() {
    [ -d "$HOME" ] && [ ! -L "$base" ]
}

prepare() {
    base_is_safe || fail home
    mkdir -p "$base" 2>/dev/null && chmod 700 "$base" 2>/dev/null || fail home
}

find_tool() {
    for tool in "$(command -v cloudflared 2>/dev/null)" /usr/local/bin/cloudflared /usr/bin/cloudflared \
        /opt/homebrew/bin/cloudflared "$HOME/.local/bin/cloudflared" "$base/bin/cloudflared"; do
        case $tool in /*) [ -f "$tool" ] && [ -x "$tool" ] && return 0 ;; esac
    done
    tool=
    return 1
}

# Take a share away: out of sight of its watcher first, which then ends too.
forget() {
    mv "$1" "$1.gone" && clear_away "$1.gone"
} 2>/dev/null

stop() {
    pid=$(first "$1/pid")
    # Started this very moment, it has not written its number yet.
    if [ -z "$pid" ] && [ ! -e "$1/over" ]; then
        sleep 2
        pid=$(first "$1/pid")
    fi
    finish "$pid" "$1" || return 1
    forget "$1"
    return 0
}

describe() {
    echo "share $2"
    echo "state $3"
    echo "left $4"
    echo "url $(first "$1/link")"
    echo "target $(first "$1/target")"
    echo "header $(first "$1/header")"
    echo "insecure $(first "$1/insecure")"
}

# One share, or nothing where it is over. With a second argument, why.
show() {
    dir="$base/$1"
    [ -d "$dir" ] && [ ! -L "$dir" ] || return 0
    now=$(date +%s)
    end=$(first "$dir/end")
    started=$(first "$dir/started")
    # Half written: somebody starts it right now, or never finished to.
    number "$end" || end=$now
    number "$started" || started=$now
    left=$((end - now))
    pid=$(first "$dir/pid")
    if ours "$pid" "$dir"; then
        if [ $left -le 0 ]; then
            # Its watcher is gone, or is at it this moment.
            stop "$dir"
        elif [ -s "$dir/link" ]; then
            describe "$dir" "$1" up $left
        else
            describe "$dir" "$1" starting $left
        fi
    elif [ -z "$pid" ] && [ ! -e "$dir/over" ] && [ $((now - started)) -lt 10 ]; then
        describe "$dir" "$1" starting $left
    elif [ $# -gt 1 ]; then
        describe "$dir" "$1" ended 0
        # Its last words, for the one who started it.
        echo "why $(grep -v ' INF ' "$dir/log" 2>/dev/null | tail -n 1 | cut -c1-600)"
        forget "$dir"
    elif [ $((now - started)) -gt 120 ]; then
        forget "$dir"
    fi
}

look() {
    echo "system $(uname -s) $(uname -m)"
    if base_is_safe && find_tool; then
        echo "tool $tool"
        echo "version $("$tool" --version 2>/dev/null < /dev/null | head -n 1 | cut -c1-120)"
        [ "$tool" = "$base/bin/cloudflared" ] && echo "fetched 1"
    fi
    if base_is_safe && [ -d "$base" ]; then
        for dir in "$base"/*; do
            named "${dir##*/}" && show "${dir##*/}"
        done
    fi
    echo sockets
    ss -tulnp 2>/dev/null || netstat -tulnp 2>/dev/null || netstat -an 2>/dev/null
}

# start ID SECONDS CEILING TARGET HEADER INSECURE
start() {
    prepare
    find_tool || fail tool
    dir="$base/$1"
    mkdir "$dir" 2>/dev/null || fail home
    now=$(date +%s)
    echo "$now" > "$dir/started"
    echo $((now + $2)) > "$dir/end"
    echo "$4" > "$dir/target"
    echo "$5" > "$dir/header"
    echo "$6" > "$dir/insecure"
    # Said to be the configuration, so that the person's own config.yml is
    # not: with one, cloudflared may serve what stands in there.
    : > "$dir/none.yml" || fail home
    { echo "$shared"; cat; } > "$dir/watch.sh" <<'WATCH' || fail home
# watch.sh DIRECTORY CLOUDFLARED CEILING ARGUMENTS...
dir=$1 tool=$2 ceiling=$3
shift 3
cd /
# The person's own settings for their own tunnels are not for this one.
for name in $(env | sed -n 's/^\(TUNNEL_[A-Z0-9_]*\)=.*/\1/p'); do unset "$name"; done

run() {
    # Should this script be killed, `timeout` still ends the tunnel some
    # day. Older busybox wants its number after -t; some have none at all.
    if timeout 5 true 2>/dev/null; then set -- timeout "$ceiling" "$@"
    elif timeout -t 5 true 2>/dev/null; then set -- timeout -t "$ceiling" "$@"
    fi
    exec "$@"
}
# It writes its own number down, and then becomes cloudflared.
run sh -c 'echo $$ > "$0/pid"; exec "$@"' "$dir" "$tool" "$@" >> "$dir/log" 2>&1 < /dev/null &
child=$!
pid=
while kill -0 $child 2>/dev/null; do
    [ -n "$pid" ] || { [ -s "$dir/pid" ] && read -r pid < "$dir/pid"; }
    # Read anew each time: this is how a share is extended, or taken away.
    end=
    [ -r "$dir/end" ] && read -r end < "$dir/end"
    case $end in '' | *[!0-9]*) break ;; esac
    left=$((end - $(date +%s)))
    [ $left -gt 0 ] || break
    pause=3
    if [ ! -s "$dir/link" ]; then
        pause=1
        # The link is printed before it leads anywhere: only a registered
        # connection makes it work.
        if grep -q -e 'Registered tunnel connection' -e 'Connection [0-9a-f-]* registered' "$dir/log"; then
            sed -n 's/.*|  *\(https:\/\/[a-z0-9-]*\.trycloudflare\.com\)  *|.*/\1/p' "$dir/log" | head -n 1 > "$dir/link.new"
            mv "$dir/link.new" "$dir/link"
        fi
    elif [ "$(wc -c < "$dir/log")" -gt 1000000 ]; then
        # Each request that fails is a line, and strangers send requests.
        : > "$dir/log"
    fi
    [ $left -lt $pause ] && pause=$left
    sleep "$pause"
done
if kill -0 $child 2>/dev/null; then
    finish "$pid" "$dir"
    kill -TERM $child 2>/dev/null
    [ -d "$dir" ] && clear_away "$dir"
elif [ -d "$dir" ]; then
    # It ended by itself. Whoever started it may want to know why.
    : > "$dir/over"
fi
WATCH
    id=$1 ceiling=$3 target=$4 header=$5 insecure=$6
    set -- tunnel --config "$dir/none.yml" --no-autoupdate --grace-period 1s --url "$target"
    [ -n "$header" ] && set -- "$@" --http-host-header "$header"
    [ "$insecure" = 1 ] && set -- "$@" --no-tls-verify
    # A session of its own: it outlives this connection.
    alone=nohup
    command -v setsid >/dev/null 2>&1 && alone=setsid
    $alone sh "$dir/watch.sh" "$dir" "$tool" "$ceiling" "$@" > /dev/null 2>&1 < /dev/null &
    echo "started $id"
}

# extend ID SECONDS CEILING: later by that much, though never past the ceiling.
extend() {
    dir="$base/$1"
    end=$(first "$dir/end")
    started=$(first "$dir/started")
    pid=$(first "$dir/pid")
    number "$end" && number "$started" && ours "$pid" "$dir" && [ "$end" -gt "$(date +%s)" ] || fail over
    end=$((end + $2))
    last=$((started + $3))
    [ $end -gt $last ] && end=$last
    echo $end > "$dir/end.new" && mv "$dir/end.new" "$dir/end" || fail home
    show "$1"
}

checksum() {
    if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"
    elif command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1"
    elif command -v openssl >/dev/null 2>&1; then openssl dgst -sha256 -r "$1"
    fi | cut -d ' ' -f 1
}

# fetch URL SHA256
fetch() {
    prepare
    mkdir -p "$base/bin" && [ ! -L "$base/bin" ] || fail home
    part="$base/bin/part.$$"
    trap 'rm -f "$part"' EXIT
    if command -v curl >/dev/null 2>&1; then
        why=$(curl -fsSL --proto '=https' --proto-redir '=https' --max-time 280 -o "$part" "$1" 2>&1) ||
            fail "download $(echo "$why" | tail -n 1 | cut -c1-300)"
    elif command -v wget >/dev/null 2>&1; then
        why=$(wget -q -O "$part" "$1" 2>&1) || fail "download $(echo "$why" | tail -n 1 | cut -c1-300)"
    else
        fail downloader
    fi
    sum=$(checksum "$part")
    [ -n "$sum" ] || fail summer
    [ "$sum" = "$2" ] || fail checksum
    chmod 700 "$part"
    "$part" --version > /dev/null 2>&1 < /dev/null || fail unusable
    mv "$part" "$base/bin/cloudflared" || fail home
    echo fetched
}

# What `fetch` left, and with it the directory, unless a share is in there.
remove() {
    base_is_safe || fail home
    rm -f "${base:?}/bin/cloudflared"
    rmdir "${base:?}/bin" "${base:?}" 2>/dev/null
    echo removed
}

command=$1
shift
case $command in
    look) look ;;
    start) start "$@" ;;
    show) show "$1" telling ;;
    extend) extend "$@" ;;
    stop)
        base_is_safe || fail home
        [ ! -d "$base/$1" ] || stop "$base/$1" || fail stop
        echo stopped
        ;;
    fetch) fetch "$@" ;;
    remove) remove ;;
esac
