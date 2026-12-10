package dev.afina.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalculatorTest {
    @Test fun basicArithmetic() {
        assertEquals(4.0, Calculator.eval("2+2")!!, 1e-9)
        assertEquals(14.0, Calculator.eval("2+3*4")!!, 1e-9)
        assertEquals(20.0, Calculator.eval("(2+3)*4")!!, 1e-9)
        assertEquals(2.5, Calculator.eval("10/4")!!, 1e-9)
    }

    @Test fun russianWords() {
        assertEquals(4.0, Calculator.eval("два плюс два")!!, 1e-9)
        assertEquals(24.0, Calculator.eval("восемь умножить на три")!!, 1e-9)
        assertEquals(7.0, Calculator.eval("3 плюс четыре")!!, 1e-9)
    }

    @Test fun percentagesAndRoots() {
        assertEquals(90.0, Calculator.eval("18 процентов от 500")!!, 1e-9)
        assertEquals(7.0, Calculator.eval("корень из 49")!!, 1e-9)
        assertEquals(49.0, Calculator.eval("7 в квадрате")!!, 1e-9)
        assertEquals(8.0, Calculator.eval("2 в кубе")!!, 1e-9)
        assertEquals(1024.0, Calculator.eval("2 в степени 10")!!, 1e-9)
    }

    @Test fun rejectsDangerousOrInvalid() {
        assertNull(Calculator.eval("2/0"))
        assertNull(Calculator.eval("2^1000"))
        assertNull(Calculator.eval("Runtime.getRuntime()"))
        assertNull(Calculator.eval("файл"))
        assertNull(Calculator.eval(""))
    }

    @Test fun formatRussianDecimal() {
        assertEquals("2,5", Calculator.format(2.5))
        assertEquals("4", Calculator.format(4.0))
    }
}
