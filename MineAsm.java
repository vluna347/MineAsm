package mars.mips.instructions.customlangs;

import mars.*;
import mars.mips.hardware.*;
import mars.mips.instructions.*;
import mars.util.SystemIO;

/**
 * REGISTER MAPPING (MineASM name -> MARS register):
 *   R0 = $zero  (always 0)          R4 = $t4  player y
 *   R1 = $t1    temporary           R5 = $t5  direction (0 N, 1 E, 2 S, 3 W)
 *   R2 = $t2    temporary           R6 = $t6  health
 *   R3 = $t3    player x            R7 = $t7  inventory count / loop counter
 *
 * WORLD: 8x8 grid, (0,0) top-left, y grows downward.
 *   block IDs: 0 empty, 1 dirt, 2 stone, 3 wood
 *   Player starts at (0,0) facing EAST with health 20 and 5 of each block.
 *
 * INSTRUCTIONS (the top 4 bits of each 32-bit word are the MineASM opcode
 * from the spec; MARS needs 32-bit words, so the rest is padding/operands):
 *   spawn                 (re)create the world, put player at start
 *   movi  $t1, 10         register = constant
 *   addr  $t1,$t2,$t3     $t1 = $t2 + $t3
 *   subr  $t1,$t2,$t3     $t1 = $t2 - $t3
 *   load  $t1, 16         $t1 = memory[16]       (memory has 32 words, 0..31)
 *   store $t1, 16         memory[16] = $t1
 *   move  3               walk forward 3 squares (stops at walls/blocks)
 *   turn  0               0 = LEFT, 1 = RIGHT
 *   mine  2               mine block in front (1 dirt, 2 stone, 3 wood)
 *   place 3               place block in front (uses inventory)
 *   beqr  $t1,$t2,label   branch if equal
 *   jump  label           jump to label
 *   halt                  stop the program
 *
 * ADD/SUB/BEQ are named ADDR/SUBR/BEQR because plain add/sub/beq already
 * exist in MIPS with the same operand pattern.
 */
 
public class MineAsm extends CustomAssembly {

    // MARS register numbers
    private static final int REG_X = 11;    // $t3
    private static final int REG_Y = 12;    // $t4
    private static final int REG_DIR = 13;  // $t5
    private static final int REG_HP = 14;   // $t6

    private static final int SIZE = 8;
    private static final int NORTH = 0, EAST = 1, SOUTH = 2, WEST = 3;
    private static final int START_HEALTH = 20;
    private static final int START_INVENTORY = 5;

    // simulated state (lives for the whole MARS session)
    private static final int[] world = new int[SIZE * SIZE];
    private static final int[] mem = new int[32];
    private static boolean needsInit = true;

    @Override
    public String getName() {
        return "MineASM";
    }

    @Override
    public String getDescription() {
        return "Minecraft-inspired assembly: move, turn, mine and place blocks in an 8x8 world.";
    }

    //World helpers

    private static void initWorld() {
        for (int i = 0; i < world.length; i++) world[i] = 0;
        for (int i = 0; i < mem.length; i++) mem[i] = 0;
        // preset blocks: {x, y, id}
        int[][] blocks = { {3, 0, 2}, {5, 2, 2}, {2, 3, 1}, {6, 5, 3} };
        for (int[] b : blocks) world[b[1] * SIZE + b[0]] = b[2];
        mem[0x10] = mem[0x11] = mem[0x12] = START_INVENTORY;
        setReg(REG_X, 0);
        setReg(REG_Y, 0);
        setReg(REG_DIR, EAST);
        setReg(REG_HP, START_HEALTH);
        needsInit = false;
    }

    private static void ensureInit() {
        if (needsInit) initWorld();
    }

    private static int getReg(int r) {
        return RegisterFile.getValue(r);
    }

    private static void setReg(int r, int v) {
        if (r != 0) RegisterFile.updateRegister(r, v);
    }

    /* Mirror player state into memory 0x00..0x03 (as in the spec). */
    private static void syncMem() {
        mem[0] = getReg(REG_X);
        mem[1] = getReg(REG_Y);
        mem[2] = getReg(REG_DIR);
        mem[3] = getReg(REG_HP);
    }

    /* Block ID at (x,y), or -1 if outside the world. */
    private static int cell(int x, int y) {
        if (x < 0 || x >= SIZE || y < 0 || y >= SIZE) return -1;
        return world[y * SIZE + x];
    }

    private static int frontX() {
        int x = getReg(REG_X);
        int d = getReg(REG_DIR) & 3;
        if (d == EAST) return x + 1;
        if (d == WEST) return x - 1;
        return x;
    }

    private static int frontY() {
        int y = getReg(REG_Y);
        int d = getReg(REG_DIR) & 3;
        if (d == NORTH) return y - 1;
        if (d == SOUTH) return y + 1;
        return y;
    }

    private static void print(String s) {
        SystemIO.printString(s);
    }

    private static void showWorld(String title) {
        syncMem();
        StringBuilder sb = new StringBuilder();
        sb.append("\n[").append(title).append("]\n");
        int px = getReg(REG_X), py = getReg(REG_Y), dir = getReg(REG_DIR) & 3;
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                if (x == px && y == py) sb.append("^>v<".charAt(dir));
                else sb.append(".DSW".charAt(world[y * SIZE + x] & 3));
                sb.append(' ');
            }
            sb.append('\n');
        }
        sb.append("pos=(").append(px).append(",").append(py).append(")")
          .append(" health=").append(getReg(REG_HP))
          .append(" dirt=").append(mem[0x10])
          .append(" stone=").append(mem[0x11])
          .append(" wood=").append(mem[0x12]).append("\n");
        print(sb.toString());
    }

    private static boolean validBlock(int id) {
        if (id >= 1 && id <= 3) return true;
        print("\n[ERROR] invalid block id " + id + " (use 1=dirt 2=stone 3=wood)\n");
        return false;
    }

    /* Non-delayed branch: same maths MARS uses for beq/bne. */
    private static void branchTo(int displacement) {
        RegisterFile.setProgramCounter(
                RegisterFile.getProgramCounter() + (displacement << 2) - 4);
    }


    @Override
    protected void populate() {

        //SPAWN, creates the world and places the player in it
        instructionList.add(new BasicInstruction("spawn",
                "Create the world and put the player at the start (0,0) facing east",
                BasicInstructionFormat.R_FORMAT,
                "111000 00000 00000 00000 00000 000000",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        initWorld();
                        showWorld("SPAWN");
                    }
                }));

        //MOVI, Puts a constant into a register
        instructionList.add(new BasicInstruction("movi $t1,100",
                "Put a constant into a register : $t1 = immediate",
                BasicInstructionFormat.I_FORMAT,
                "000100 fffff 00000 ssssssssssssssss",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        setReg(ops[0], ops[1] & 0xFFFF);
                    }
                }));

        //ADDR, Adds two registers
        instructionList.add(new BasicInstruction("addr $t1,$t2,$t3",
                "Add two registers : $t1 = $t2 + $t3",
                BasicInstructionFormat.R_FORMAT,
                "001000 sssss ttttt fffff 00000 000000",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        setReg(ops[0], getReg(ops[1]) + getReg(ops[2]));
                    }
                }));

        //SUBR, subtracts two registers
        instructionList.add(new BasicInstruction("subr $t1,$t2,$t3",
                "Subtract two registers : $t1 = $t2 - $t3",
                BasicInstructionFormat.R_FORMAT,
                "001100 sssss ttttt fffff 00000 000000",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        setReg(ops[0], getReg(ops[1]) - getReg(ops[2]));
                    }
                }));

        //Load, Loads from MineASM memory
        instructionList.add(new BasicInstruction("load $t1,100",
                "Load from MineASM memory (0..31) : $t1 = memory[address]",
                BasicInstructionFormat.I_FORMAT,
                "010000 fffff 00000 ssssssssssssssss",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        int addr = ops[1] & 0xFFFF;
                        if (addr >= mem.length) {
                            print("\n[ERROR] LOAD address " + addr + " out of range (0..31)\n");
                            return;
                        }
                        syncMem();
                        setReg(ops[0], mem[addr]);
                    }
                }));

        //Store, will store to MineASM memory
        instructionList.add(new BasicInstruction("store $t1,100",
                "Store to MineASM memory (0..31) : memory[address] = $t1",
                BasicInstructionFormat.I_FORMAT,
                "010100 fffff 00000 ssssssssssssssss",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        int addr = ops[1] & 0xFFFF;
                        if (addr >= mem.length) {
                            print("\n[ERROR] STORE address " + addr + " out of range (0..31)\n");
                            return;
                        }
                        mem[addr] = getReg(ops[0]);
                    }
                }));

        // Move, moves player 
        instructionList.add(new BasicInstruction("move 100",
                "Move forward N squares (stops early if blocked)",
                BasicInstructionFormat.I_FORMAT,
                "011000 00000 00000 ffffffffffffffff",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int n = statement.getOperands()[0] & 0xFFFF;
                        int moved = 0;
                        boolean blocked = false;
                        for (int i = 0; i < n; i++) {
                            int nx = frontX(), ny = frontY();
                            if (cell(nx, ny) != 0) { blocked = true; break; }
                            setReg(REG_X, nx);
                            setReg(REG_Y, ny);
                            moved++;
                        }
                        showWorld("MOVE " + n + " (moved " + moved + (blocked ? ", BLOCKED" : "") + ")");
                    }
                }));

        // Turn, turns player
        instructionList.add(new BasicInstruction("turn 100",
                "Turn the player : 0 = LEFT, 1 = RIGHT",
                BasicInstructionFormat.I_FORMAT,
                "011100 00000 00000 ffffffffffffffff",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int t = statement.getOperands()[0] & 0xFFFF;
                        int d = getReg(REG_DIR) & 3;
                        if (t == 0) d = (d + 3) & 3;
                        else if (t == 1) d = (d + 1) & 3;
                        else {
                            print("\n[ERROR] TURN needs 0 (LEFT) or 1 (RIGHT)\n");
                            return;
                        }
                        setReg(REG_DIR, d);
                        showWorld(t == 0 ? "TURN LEFT" : "TURN RIGHT");
                    }
                }));

        // Mine, Mines block for player
        instructionList.add(new BasicInstruction("mine 100",
                "Mine the block in front of the player (1 dirt, 2 stone, 3 wood)",
                BasicInstructionFormat.I_FORMAT,
                "100000 00000 00000 ffffffffffffffff",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int id = statement.getOperands()[0] & 0xFFFF;
                        if (!validBlock(id)) return;
                        int fx = frontX(), fy = frontY();
                        if (cell(fx, fy) != id) {
                            showWorld("MINE " + id + " FAILED (no such block in front)");
                            return;
                        }
                        world[fy * SIZE + fx] = 0;
                        mem[0x10 + id - 1]++;
                        showWorld("MINE " + id);
                    }
                }));

        // Place, Places block for player
        instructionList.add(new BasicInstruction("place 100",
                "Place a block in front of the player (1 dirt, 2 stone, 3 wood)",
                BasicInstructionFormat.I_FORMAT,
                "100100 00000 00000 ffffffffffffffff",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int id = statement.getOperands()[0] & 0xFFFF;
                        if (!validBlock(id)) return;
                        int fx = frontX(), fy = frontY();
                        if (cell(fx, fy) != 0) {
                            showWorld("PLACE " + id + " FAILED (space not free)");
                            return;
                        }
                        if (mem[0x10 + id - 1] <= 0) {
                            showWorld("PLACE " + id + " FAILED (none in inventory)");
                            return;
                        }
                        mem[0x10 + id - 1]--;
                        world[fy * SIZE + fx] = id;
                        showWorld("PLACE " + id);
                    }
                }));

        // BEQR, goes to registers if equal
        instructionList.add(new BasicInstruction("beqr $t1,$t2,label",
                "Branch if registers equal : go to label if $t1 == $t2",
                BasicInstructionFormat.I_BRANCH_FORMAT,
                "101000 fffff sssss tttttttttttttttt",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        if (getReg(ops[0]) == getReg(ops[1])) branchTo(ops[2]);
                    }
                }));

        // Jump, jumps to statement label
        instructionList.add(new BasicInstruction("jump label",
                "Jump to the statement at the label",
                BasicInstructionFormat.J_FORMAT,
                "101100 ffffffffffffffffffffffffff",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        int[] ops = statement.getOperands();
                        RegisterFile.setProgramCounter(
                                (RegisterFile.getProgramCounter() & 0xF0000000) | (ops[0] << 2));
                    }
                }));

        // Halt, stops program
        instructionList.add(new BasicInstruction("halt",
                "Stop the MineASM program",
                BasicInstructionFormat.R_FORMAT,
                "111100 00000 00000 00000 00000 000000",
                new SimulationCode() {
                    public void simulate(ProgramStatement statement) throws ProcessingException {
                        ensureInit();
                        showWorld("HALT");
                        needsInit = true;               // fresh world on the next run
                        throw new ProcessingException(); // normal termination
                    }
                }));
    }
}