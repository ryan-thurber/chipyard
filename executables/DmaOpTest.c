// Functional test for the DMA's element-wise add/multiply (Task 2).
// Checks that each 32-bit element is computed independently: overflow in one
// element must not carry into its neighbour. Even indices sit in the low lane
// of a 64-bit beat, odd indices in the high lane, so every case is placed in
// both positions.
#include <stdio.h>
#include <stdint.h>

#define DMA_BASE      0x20000000
#define DMA_SRC_REG1  (DMA_BASE + 0x00)
#define DMA_SRC_REG2  (DMA_BASE + 0x08)
#define DMA_DST_REG   (DMA_BASE + 0x10)
#define DMA_LENGTH    (DMA_BASE + 0x18)
#define DMA_CONTROL   (DMA_BASE + 0x20)
#define DMA_IRQ       (DMA_BASE + 0x24)
#define DMA_OP        (DMA_BASE + 0x28)

#define OP_ADD 0
#define OP_MUL 1

#define REG32(addr) (*(volatile uint32_t*)(uintptr_t)(addr))
#define REG64(addr) (*(volatile uint64_t*)(uintptr_t)(addr))

#define N 8   // 32 bytes = 4 beats; length must be a multiple of 8

static uint32_t a[N] __attribute__((aligned(64))) =
    {0xFFFFFFFF, 0x00000001, 0x80000000, 0x80000000, 0x00010000, 0x00010000, 12345, 0xFFFFFFFF};
static uint32_t b[N] __attribute__((aligned(64))) =
    {0x00000001, 0xFFFFFFFF, 0x00000002, 0x00000002, 0x00010000, 0x00010000, 67890, 0xFFFFFFFF};
static volatile uint32_t dst[N] __attribute__((aligned(64)));

// Runs one DMA op. Completion is detected by polling the IRQ-pending bit:
// it is cleared before the start and only set by the DMA when it finishes,
// so a stale DONE from a previous run cannot be mistaken for this one.
static void dma_run(uint32_t op) {
    REG64(DMA_SRC_REG1) = (uintptr_t)a;
    REG64(DMA_SRC_REG2) = (uintptr_t)b;
    REG64(DMA_DST_REG)  = (uintptr_t)dst;
    REG32(DMA_LENGTH)   = sizeof(a);
    REG32(DMA_OP)       = op;
    REG32(DMA_IRQ)      = 0;
    REG32(DMA_CONTROL)  = 1;
    while (REG32(DMA_IRQ) == 0) ;
    REG32(DMA_IRQ) = 0;
}

static int check(uint32_t op, const char *name) {
    int errors = 0;
    for (int i = 0; i < N; i++) dst[i] = 0xDEADBEEF;
    dma_run(op);
    for (int i = 0; i < N; i++) {
        uint32_t expect = (op == OP_MUL) ? a[i] * b[i] : a[i] + b[i];
        printf("%s[%d]: 0x%08x %c 0x%08x = 0x%08x (expect 0x%08x)%s\n",
               name, i, a[i], op == OP_MUL ? '*' : '+', b[i], dst[i], expect,
               dst[i] == expect ? "" : "  <-- MISMATCH");
        if (dst[i] != expect) errors++;
    }
    return errors;
}

int main(void) {
    int errors = check(OP_ADD, "add") + check(OP_MUL, "mul");
    if (errors) {
        printf("DmaOpTest FAILED: %d mismatches\n", errors);
        return 1;
    }
    printf("DmaOpTest passed\n");
    return 0;
}
