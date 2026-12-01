package chipyard.example

import chisel3._
import chisel3.util._

import freechips.rocketchip.diplomacy._

// lane-wise operations
object PimOp extends ChiselEnum {
  val Add, Mul = Value
}

object PimBankState extends ChiselEnum {
  val Idle, RdA, RdB, Exec = Value
}

class PimCmd(val rowBits: Int) extends Bundle {
  val op     = PimOp()
  val rowA   = UInt(rowBits.W)
  val rowB   = UInt(rowBits.W)
  val rowDst = UInt(rowBits.W)
  val len    = UInt((rowBits + 1).W)
}

class PimHostReq(rowBits: Int, wordBits: Int) extends Bundle {
  val row   = UInt(rowBits.W)
  val write = Bool()
  val data  = UInt(wordBits.W)
  val mask  = UInt((wordBits / 8).W)
}

class PimBank(depth: Int, wordBits: Int = 64, laneBits: Int = 32) extends Module {
  require(isPow2(depth), "depth must be a power of two")
  require(wordBits % laneBits == 0, "wordBits must be a multiple of laneBits")
  
  val rowBits = log2Ceil(depth)
  val nLanes  = wordBits/ laneBits
  val nBytes = wordBits / 8

  val io = IO(new Bundle {
    val host = new Bundle {
	  val req  = Flipped(Decoupled(new PimHostReq(rowBits, wordBits)))
	  val resp = Valid(UInt(wordBits.W))
	}
	
	val cmd  = Flipped(Valid(new PimCmd(rowBits)))
	val busy = Output(Bool())
  })

  // has 1 read port and 1 write port
  val mem = SyncReadMem(depth, Vec(nBytes, UInt(8.W)))
  
  val rdAddr = WireDefault(0.U(rowBits.W))
  val rdEn   = WireDefault(false.B)
  val rdData = mem.read(rdAddr, rdEn).asUInt
  
  val wrEn   = WireDefault(false.B)
  val wrAddr = WireDefault(0.U(rowBits.W))
  val wrData = WireDefault(0.U(wordBits.W))
  val wrMask = Wire(UInt(nBytes.W))
  wrMask     := ((BigInt(1) << nBytes) - 1).U
  
  when(wrEn) {
    mem.write(wrAddr, VecInit.tabulate(nBytes)(i => wrData(8* i + 7, 8*i)), wrMask.asBools)
  }
  
  //lane-wise alu
  def ALU(op: PimOp.Type, a: UInt, b: UInt): UInt = {
    val res = Wire(Vec(nLanes, UInt(laneBits.W)))
	for(i <- 0 until nLanes) {
	  val x   = a((i + 1) * laneBits - 1, i * laneBits)
	  val y   = b((i + 1) * laneBits - 1, i * laneBits)
	  res(i) := 0.U
	  
	  switch(op) {
	    is(PimOp.Add) { res(i) := (x + y) }
		is(PimOp.Mul) { res(i) := (x * y)(laneBits - 1, 0)}
	  }
	}
	res.asUInt
  }
  
  
  // Operation Finite State Machine
  val state = RegInit(PimBankState.Idle)
  val cmd   = Reg(new PimCmd(rowBits))
  val idx   = Reg(UInt((rowBits + 1).W))
  val opA   = Reg(UInt(wordBits.W))
  
  val idle = state === PimBankState.Idle
  io.busy := !idle
  
  def rowAddr(base: UInt): UInt = (base + idx)(rowBits - 1, 0)
  
  io.host.req.ready := idle
  val hostRd = io.host.req.fire && !io.host.req.bits.write
  val hostWr = io.host.req.fire &&  io.host.req.bits.write
  
  when(idle) {
    rdAddr := io.host.req.bits.row
	rdEn   := hostRd
	wrAddr := io.host.req.bits.row
	wrData := io.host.req.bits.data
	wrMask := io.host.req.bits.mask
	wrEn   := hostWr
  }
  io.host.resp.valid := RegNext(hostRd, false.B)
  io.host.resp.bits := rdData
  
  switch(state) {
    is(PimBankState.Idle) {
	  when(io.cmd.valid && io.cmd.bits.len =/= 0.U) {
	    cmd   := io.cmd.bits
		idx   := 0.U
		state := PimBankState.RdA
      }
	}
	is(PimBankState.RdA) {
	  rdAddr := rowAddr(cmd.rowA)
	  rdEn   := true.B
	  state  := PimBankState.RdB
	}
	is(PimBankState.RdB) {
	  opA    := rdData
	  rdAddr := rowAddr(cmd.rowB)
	  rdEn   := true.B
	  state  := PimBankState.Exec
	}
	is(PimBankState.Exec) {
	  wrAddr := rowAddr(cmd.rowDst)
	  wrData := ALU(cmd.op, opA, rdData)
	  wrEn   := true.B
	  
	  val next = idx + 1.U
	  idx := next
	  when(next === cmd.len) {
	    state := PimBankState.Idle
	  }.otherwise {
	    state := PimBankState.RdA
	  }
	}
  }
}