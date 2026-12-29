package io.horizontalsystems.ethereumkit.contracts

import io.horizontalsystems.ethereumkit.models.Address
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger

class ContractMethodHelperTest {

    @Test
    fun decodeABI_arraysAndStructs_returnsValues() {
        val data = word(0x40) + word(7) + word(2) + word(1) + word(2)

        val (addresses, number) = ContractMethodHelper.decodeABI(data, listOf(List::class, BigInteger::class))
        val words = ContractMethodHelper.decodeABI(data, listOf(Bytes32Array::class)).single() as Bytes32Array
        val struct = ContractMethodHelper.decodeABI(
            word(0x40) + word(0) + word(0x40) + word(9) + word(3) + byteArrayOf(1, 2, 3),
            listOf(ContractMethodHelper.DynamicStruct(listOf(ByteArray::class, BigInteger::class)))
        ).single() as List<*>

        assertEquals(listOf(Address(word(1)), Address(word(2))), addresses)
        assertEquals(7.toBigInteger(), number)
        assertArrayEquals(arrayOf(word(1), word(2)), words.array)
        assertArrayEquals(byteArrayOf(1, 2, 3), struct[0] as ByteArray)
        assertEquals(9.toBigInteger(), struct[1])
    }

    @Test
    fun decodeABI_staticStructBetweenArguments_keepsPositions() {
        val staticStruct = ContractMethodHelper.StaticStruct(listOf(Address::class, BigInteger::class))
        val types = listOf(Address::class, staticStruct, ByteArray::class)
        val data = word(1) + word(2) + word(3) + word(0x80) + word(2) + byteArrayOf(4, 5)

        val (address, struct, bytes) = ContractMethodHelper.decodeABI(data, types)

        assertEquals(Address(word(1)), address)
        assertEquals(listOf(Address(word(2)), 3.toBigInteger()), struct)
        assertArrayEquals(byteArrayOf(4, 5), bytes as ByteArray)
        assertThrows(IndexOutOfBoundsException::class.java) {
            ContractMethodHelper.decodeABI(data.copyOf(2 * 32), types)
        }
    }

    @Test
    fun decodeABI_malformedDynamicArgument_throwsIndexOutOfBounds() {
        val types = listOf(
            List::class,
            Bytes32Array::class,
            BytesArray::class,
            ByteArray::class,
            ContractMethodHelper.DynamicStruct(listOf(BigInteger::class)),
        )
        val overflow = BigInteger.ONE.shiftLeft(32)
        val offsets = mapOf(
            "outside data" to word(0x1000),
            "negative as Int" to word(BigInteger.ONE.shiftLeft(31)),
            "2^32 above a valid one" to word(overflow + 0x20.toBigInteger()),
        )

        for (type in types) for ((name, offset) in offsets) {
            assertThrows("$type, offset $name", IndexOutOfBoundsException::class.java) {
                ContractMethodHelper.decodeABI(offset + word(0) + word(0), listOf(type))
            }
        }
        for (type in types.dropLast(1)) for (count in listOf(0x21.toBigInteger(), Int.MAX_VALUE.toBigInteger(), overflow)) {
            assertThrows("$type, size $count", IndexOutOfBoundsException::class.java) {
                ContractMethodHelper.decodeABI(word(0x20) + word(count) + word(0), listOf(type))
            }
        }
    }

    private fun word(value: Int) = word(value.toBigInteger())

    private fun word(value: BigInteger): ByteArray = value.toByteArray().let { ByteArray(32 - it.size) + it }
}
