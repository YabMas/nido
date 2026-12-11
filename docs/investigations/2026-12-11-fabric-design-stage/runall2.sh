#!/bin/bash
cd /private/tmp/claude-501/s/098229764422/scratchpad/sim; mkdir -p out2
for home in canvas facts; do for f in scenarios2/*.clj; do n=$(basename $f .clj)
  SIM_HOME=$home ./run2.sh $f > out2/$home-$n.out 2>&1 & done; done; wait
cat out2/*.out
