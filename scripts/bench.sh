#!/usr/bin/env bash
# Mede o container no aparelho: FPS pelo contador de swaps e as funções mais
# caras pelo simpleperf. É a bancada que decide se uma otimização fica.
#
# Uso:
#   ./scripts/bench.sh                 # 30 s, medindo o build instalado
#   ./scripts/bench.sh 60              # 60 s
#   ./scripts/bench.sh 45 --pagetable  # liga a page table do JIT (A/B)
#   ./scripts/bench.sh 45 --label depois
#   ./scripts/bench.sh 30 --settle 40   # esperar mais antes de medir
#   ./scripts/bench.sh 30 --samples 3   # 3 amostras seguidas, sem reiniciar
#
# Protocolo para "antes e depois": mesma cena (mundo salvo, mesma posição,
# mesma hora do jogo), mesmo limite de FPS no painel, câmera parada durante a
# medição. O FPS sai do contador que o próprio container incrementa a cada swap.
set -euo pipefail

pkg="com.mojang.minecrlenix"
activity="$pkg/dev.armbat.MainActivity"
log="/sdcard/armbat/logs/current.log"
seconds=30
settle=15
samples=1
label=""
pagetable=0

while [ $# -gt 0 ]; do
    case "$1" in
        --pagetable) pagetable=1 ;;
        --label) shift; label="${1:-}" ;;
        --settle) shift; settle="${1:-15}" ;;
        --samples) shift; samples="${1:-1}" ;;
        -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
        *) seconds="$1" ;;
    esac
    shift
done

adb wait-for-device
model="$(adb shell getprop ro.product.model | tr -d '\r')"
soc="$(adb shell getprop ro.soc.model | tr -d '\r')"
echo "aparelho: $model ($soc)"

adb shell setprop debug.armbat.log info
# O perfil por import custa um relógio por chamada; só é ligado quando se pede.
adb shell setprop debug.armbat.profile 0
adb shell setprop debug.armbat.pagetable "$pagetable"
if [ "$pagetable" = "1" ]; then
    echo "page table do JIT: ligada"
fi

adb shell am force-stop "$pkg" >/dev/null 2>&1 || true
adb shell "rm -f $log" >/dev/null 2>&1 || true
adb shell am start -n "$activity" >/dev/null

cat <<'TXT'

Abra um mundo e deixe a câmera parada.
O boot até o menu leva ~70 s; a medição começa quando o contador de swaps aparecer.

TXT

# O trabalho é do processo do container (:guest), não do processo da Activity:
# medir o errado dá um processo parado esperando no vsync e "0 ms por frame".
guest_pid() {
    adb shell "pidof $pkg:guest 2>/dev/null || pidof $pkg" | tr -d '\r' | awk '{print $1}'
}

pid=""
for _ in $(seq 1 120); do
    pid="$(guest_pid)"
    if [ -n "$pid" ] && adb shell "grep -q 'gfx: eglSwapBuffers' $log 2>/dev/null"; then
        break
    fi
    sleep 2
done
if [ -z "$pid" ]; then
    echo "o container não subiu; veja $log" >&2
    exit 1
fi

# utime+stime de todos os threads do processo, em ticks do kernel. Com vsync
# ligado o FPS satura no painel, então o número que compara builds é o trabalho
# de CPU por frame: o que o container gastou para apresentar cada swap.
cpu_ticks() {
    adb shell "cat /proc/$1/stat 2>/dev/null" | tr -d '\r' |
        sed 's/.*) //' | awk '{print $12 + $13}'
}
hz="$(adb shell getconf CLK_TCK 2>/dev/null | tr -d '\r')"
hz="${hz:-100}"

# O carregamento inicial também apresenta frames, e com um custo que não tem
# nada a ver com o jogo: a medição começa depois que ele assenta.
echo "assentando ${settle}s (carregamento) antes de medir..."
sleep "$settle"

start_swaps="$(adb shell "grep 'gfx: eglSwapBuffers' $log | tail -1 | awk '{print \$NF}'" | tr -d '\r')"
start_ticks="$(cpu_ticks "$pid")"
start_ns="$(date +%s%N)"

{
    echo
    echo "resultado${label:+ [$label]}"
    echo "  page table: $pagetable   amostras: $samples x ${seconds}s"
    echo "  amostra   swaps      tempo     FPS     CPU/frame   CPU total"
} > "/tmp/bench-${label:-run}.txt"

i=1
while [ "$i" -le "$samples" ]; do
    start_swaps="$(adb shell "grep 'gfx: eglSwapBuffers' $log | tail -1 | awk '{print \$NF}'" | tr -d '\r')"
    start_ticks="$(cpu_ticks "$pid")"
    start_ns="$(date +%s%N)"
    echo "amostra $i/$samples: ${seconds}s a partir do swap ${start_swaps:-0}..."
    sleep "$seconds"
    end_swaps="$(adb shell "grep 'gfx: eglSwapBuffers' $log | tail -1 | awk '{print \$NF}'" | tr -d '\r')"
    end_ticks="$(cpu_ticks "$pid")"
    end_ns="$(date +%s%N)"
    elapsed=$(awk -v a="$start_ns" -v b="$end_ns" 'BEGIN { printf "%.2f", (b - a) / 1e9 }')

    fps=$(awk -v a="${start_swaps:-0}" -v b="${end_swaps:-0}" -v t="$elapsed" \
        'BEGIN { if (t > 0) printf "%.1f", (b - a) / t; else print "?" }')
    frames=$(awk -v a="${start_swaps:-0}" -v b="${end_swaps:-0}" 'BEGIN { print (b > a) ? b - a : 0 }')
    cpu_ms=$(awk -v a="${start_ticks:-0}" -v b="${end_ticks:-0}" -v hz="$hz" -v n="$frames" \
        'BEGIN { if (n > 0 && hz > 0) printf "%.2f", (b - a) * 1000 / hz / n; else print "?" }')
    cpu_total=$(awk -v a="${start_ticks:-0}" -v b="${end_ticks:-0}" -v hz="$hz" \
        'BEGIN { printf "%.1f", (b - a) / hz }')

    printf '  %-8s %6s  %7ss  %5s  %8s  %8ss\n' \
        "$i" "$frames" "$elapsed" "$fps" "$cpu_ms" "$cpu_total" | tee -a "/tmp/bench-${label:-run}.txt"
    i=$((i + 1))
done
echo
cat "/tmp/bench-${label:-run}.txt"

echo
echo "perfil (simpleperf, 20 s)..."
if adb shell "command -v simpleperf >/dev/null 2>&1"; then
    adb shell simpleperf record -p "$pid" --duration 20 -g -o /data/local/tmp/perf.data \
        >/dev/null 2>&1 || true
    adb shell simpleperf report -i /data/local/tmp/perf.data --sort dso,symbol \
        --percent-limit 1 2>/dev/null | head -40 || \
        echo "  (simpleperf não conseguiu perfil; rode como root ou use o build com Tracy)"
else
    echo "  simpleperf não existe neste aparelho; use o perfil por import:"
    echo "  adb shell setprop debug.armbat.profile 1"
    echo "  adb shell grep 'gfx: profile' $log | tail -3"
fi

echo
echo "resumo guardado em /tmp/bench-${label:-run}.txt"
