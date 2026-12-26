# Sourced by the scripts that build images: a build whose output is kept, and a failed one named as
# what it is, so nothing that comes after it is blamed for the image it did not get.
_build_out() { echo "${T:-/tmp}/${P:-nido-build}-image-build.out"; }
# image_build <docker build arguments…>: the Dockerfile on stdin where they end in `-`. Under
# DOCKER_BUILDKIT=0 the classic builder, which takes neither --progress nor --load.
image_build() {
  if [ "${DOCKER_BUILDKIT:-1}" = 0 ]; then docker build "$@" > "$(_build_out)" 2>&1
  else docker buildx build --progress plain --load "$@" > "$(_build_out)" 2>&1; fi
}
# image_failed <which image> [its output's file]: the red, the output's last lines, and the whole of
# it kept in $LOGS where the script has one. Called in the script itself, never in a pipe: it counts,
# and leaves IMAGE_FAILED set for a caller that would otherwise name another cause.
image_failed() {
  IMAGE_FAILED=1
  _f=${2:-$(_build_out)}
  bad "the image build failed: $1; what needs this image was not looked at"
  tail -15 "$_f" | cut -c1-600 | sed 's/^/  | /'
  if [ -n "${LOGS:-}" ]; then mkdir -p "$LOGS" && cp "$_f" "$LOGS/$P-image-build-failed.log" && echo "  | the whole output: $LOGS/$P-image-build-failed.log"; fi
}
