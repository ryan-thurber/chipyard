#include <stdint.h>
#include <stdio.h>

// Must match PimParams
#define PIM_CTRL   0x50000000UL
#define PIM_DATA   0x51000000UL
#define N_BANKS    4

#define REG(off)   (*(volatile uint64_t *)(PIM_CTRL + (off)))
#define PIM_STATUS 0x00
#define PIM_OP     0x08
#define PIM_ROW_A  0x10
#define PIM_ROW_B  0x18
#define PIM_ROW_D  0x20
#define PIM_LEN    0x28

enum { OP_ADD, OP_MUL };

// Word k of the window is in bank (k % N_BANKS), row (k / N_BANKS),
// so a plain array index is the logical element index.
static volatile uint64_t *const pim_mem = (volatile uint64_t *)PIM_DATA;

static int pim_run(int op, unsigned rowA, unsigned rowB, unsigned rowD, unsigned rows) {
  REG(PIM_OP)    = op;
  REG(PIM_ROW_A) = rowA;
  REG(PIM_ROW_B) = rowB;
  REG(PIM_ROW_D) = rowD;
  REG(PIM_LEN)   = rows;
  REG(PIM_STATUS) = 1;                       // start
  while (REG(PIM_STATUS) & 1) ;              // wait for busy to clear
  return (REG(PIM_STATUS) & 2) ? -1 : 0;     // err bit
}

static uint64_t ref_lane_op(int op, uint64_t a, uint64_t b) {
  uint64_t r = 0;
  for (int l = 0; l < 2; l++) {
    uint32_t x = a >> (32 * l), y = b >> (32 * l), z = 0;
    switch (op) {
      case OP_ADD: z = x + y; break;
      case OP_MUL: z = x * y; break;
    }
    r |= (uint64_t)z << (32 * l);
  }
  return r;
}

int main(void) {
  const unsigned R = 16;                      // rows per bank
  const unsigned rowA = 0, rowB = R, rowD = 2 * R;
  const unsigned n = R * N_BANKS;            // words per vector

  for (unsigned k = 0; k < n; k++) {
    pim_mem[rowA * N_BANKS + k] = ((uint64_t)(k + 7) << 32) | (k + 3);
    pim_mem[rowB * N_BANKS + k] = ((uint64_t)(k + 2) << 32) | (k + 5);
  }

  int bad = 0;
  for (int op = OP_ADD; op <= OP_MUL; op++) {
    if (pim_run(op, rowA, rowB, rowD, R)) { printf("op %d rejected\n", op); return 1; }
    for (unsigned k = 0; k < n; k++) {
      uint64_t a = pim_mem[rowA * N_BANKS + k], b = pim_mem[rowB * N_BANKS + k];
      uint64_t got = pim_mem[rowD * N_BANKS + k], exp = ref_lane_op(op, a, b);
	  printf("op %d k=%u a=%lx b=%lx got %lx exp %lx\n", op, k, a, b, got, exp);
      if (got != exp) {
        if (bad++ < 8) printf("op %d k=%u got %lx exp %lx\n", op, k, got, exp);
      }
    }
  }
  printf(bad ? "FAIL (%d mismatches)\n" : "PASS\n", bad);
  return bad != 0;
}
