#!/bin/bash
# runall.sh [policy] — every scenario, in parallel, one JVM each
cd /private/tmp/claude-501/s/098229764422/scratchpad/sim
export SIM_POLICY=${1:-protocol}; mkdir -p out/$SIM_POLICY
for f in scenarios/*.clj; do n=$(basename $f .clj); ./run.sh $f > out/$SIM_POLICY/$n.out 2>&1 & done; wait
cat out/$SIM_POLICY/*.out
