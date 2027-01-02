package ru.akvine.zond.rules.flow;

import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BitVecSort;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;

import java.util.ArrayList;
import java.util.List;

/** Тождество массива независимо от совпадения содержимого. Каждая запись учитывает возможные алиасы. */
public final class ArrayTheory {
    public static final int MAX_INPUTS = 6;

    public static final class Memory {
        public ArrayExpr<BitVecSort, BitVecSort> data;
        public final BitVecExpr size;
        public final BitVecExpr identity;
        public final boolean local;

        public Memory(ArrayExpr<BitVecSort, BitVecSort> data, BitVecExpr size, BitVecExpr identity, boolean local) {
            this.data = data;
            this.size = size;
            this.identity = identity;
            this.local = local;
        }
    }

    private final Context solver;
    private final BitVecSort word;
    private final List<Memory> inputs = new ArrayList<>();
    private int fresh;

    public ArrayTheory(Context solver, BitVecSort word) {
        this.solver = solver;
        this.word = word;
    }

    public boolean full() {
        return inputs.size() >= MAX_INPUTS;
    }

    public Memory input(String name, List<BoolExpr> path) {
        BitVecExpr size = solver.mkBVConst(name + ".length", 32);
        BitVecExpr identity = solver.mkBVConst(name + ".identity", 32);
        // Положительный номер задаёт вход, ноль означает null. Локальные массивы получают отрицательные номера.
        path.add(solver.mkBVSGE(size, solver.mkBV(0, 32)));
        path.add(solver.mkBVSGE(identity, solver.mkBV(0, 32)));
        Memory current = new Memory(solver.mkArrayConst(name, word, word), size, identity, false);
        for (Memory other : inputs) {
            path.add(solver.mkImplies(solver.mkEq(identity, other.identity),
                    solver.mkAnd(solver.mkEq(size, other.size), solver.mkEq(current.data, other.data))));
        }
        inputs.add(current);
        return current;
    }

    public Memory allocate(BitVecExpr size) {
        return new Memory(solver.mkConstArray(word, solver.mkBV(0, 32)), size, solver.mkBV(--fresh, 32), true);
    }

    public void store(Memory target, BitVecExpr index, BitVecExpr value) {
        target.data = solver.mkStore(target.data, index, value);
        if (target.local) {
            return;
        }
        for (Memory candidate : inputs) {
            if (candidate == target) {
                continue;
            }
            BoolExpr same = solver.mkEq(target.identity, candidate.identity);
            candidate.data = (ArrayExpr<BitVecSort, BitVecSort>) solver.mkITE(same, target.data, candidate.data);
        }
    }
}
