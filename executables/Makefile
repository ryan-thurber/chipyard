# Build test/benchmark programs for the TestConfig simulator.
# Flags mirror /workspace/course/benchmarks/Makefile, so every binary (and the
# CPU baseline loops in them) is compiled the same way.
#
#   source /workspace/student-work/fixEnv.sh   # or env.sh if it works
#   make                 # builds every *.c here into .riscv + .dump
#   make pim_bench.riscv EXTRA_CFLAGS=-DSIZES=1024,4096,16384

RISCV_PREFIX ?= riscv64-unknown-elf-
CC      := $(RISCV_PREFIX)gcc
OBJDUMP := $(RISCV_PREFIX)objdump

LDSCRIPT ?= /workspace/chipyard/tests/htif.ld

CFLAGS  := -std=gnu99 -O2 -Wall -Wextra -fno-common -fno-builtin-printf \
           -march=rv64imafd -mabi=lp64d -mcmodel=medany -specs=htif_nano.specs \
           $(EXTRA_CFLAGS)
LDFLAGS := -static -T $(LDSCRIPT)

SRCS  := $(wildcard *.c)
ELFS  := $(SRCS:.c=.riscv)
DUMPS := $(SRCS:.c=.dump)

.PHONY: all clean
all: $(ELFS) $(DUMPS)

%.riscv: %.c
	$(CC) $(CFLAGS) $< -o $@ $(LDFLAGS)

%.dump: %.riscv
	$(OBJDUMP) -d $< > $@

clean:
	rm -f $(ELFS) $(DUMPS) *.o
