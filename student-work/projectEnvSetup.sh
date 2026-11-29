#!/bin/bash

source env.sh

git remote add project git@github.com:ryan-thurber/chipyard.git
git fetch project

git config --global user.email "kmunifahmed@arizona.edu"
git config --global user.name "Khandoker Munif Ahmed"

git stash
git stash push -u -m "tempStash"

git checkout project/main
git submodule update --init

# Copy files into necessary spaces
cp /workspace/student-work/DMA/* /workspace/chipyard/generators/chipyard/src/main/scala/example/

# Setup the symbolic link to get dramSim2 to work
ln -s /workspace/chipyard/generators/testchipip/src/main/resources/dramsim2_ini/ /workspace/chipyard/sims/verilator/dramsim2_ini

cp -r /workspace/student-work/Executables/. /workspace/chipyard/tests

cd /workspace/student-work/Executables/
shopt -s nullglob
files=(*)
TARGET_WORD="add_executable(pwm pwm.c)"
cd /workspace/chipyard/

for file in "${files[@]}"; do
    echo "${file}"
    sed -i "s/${TARGET_WORD}/add_executable(${file%.*} $file)\n${TARGET_WORD}/" /workspace/chipyard/tests/CMakeLists.txt
done
# Build and compile test programs
cd /workspace/chipyard/tests
cmake -B build
cmake --build build

cd /workspace/chipyard

git stash pop