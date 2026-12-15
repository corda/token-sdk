package com.r3.corda.lib.tokens.workflows

import com.r3.corda.lib.tokens.contracts.states.FungibleToken
import liquibase.change.custom.CustomSqlChange
import liquibase.database.Database
import liquibase.database.core.PostgresDatabase
import liquibase.database.jvm.JdbcConnection
import liquibase.exception.ValidationErrors
import liquibase.resource.ResourceAccessor
import liquibase.statement.SqlStatement
import liquibase.statement.core.UpdateStatement
import net.corda.core.contracts.StateRef
import net.corda.core.crypto.SecureHash
import net.corda.core.crypto.toStringShort
import net.corda.core.internal.readFully
import net.corda.core.serialization.SerializationContext
import net.corda.core.serialization.deserialize
import net.corda.core.serialization.internal.SerializationEnvironment
import net.corda.core.serialization.internal._allEnabledSerializationEnvs
import net.corda.core.serialization.internal._inheritableContextSerializationEnv
import net.corda.core.serialization.internal.effectiveSerializationEnv
import net.corda.core.transactions.SignedTransaction
import net.corda.core.utilities.contextLogger
import net.corda.serialization.internal.AMQP_P2P_CONTEXT
import net.corda.serialization.internal.AMQP_STORAGE_CONTEXT
import net.corda.serialization.internal.CordaSerializationMagic
import net.corda.serialization.internal.SerializationFactoryImpl
import net.corda.serialization.internal.amqp.AbstractAMQPSerializationScheme
import net.corda.serialization.internal.amqp.amqpMagic
import java.sql.ResultSet


class OwnerMigration : CustomSqlChange {

	companion object {
		private val logger = contextLogger()
	}

	private object AMQPInspectorSerializationScheme : AbstractAMQPSerializationScheme(emptyList()) {
		override fun canDeserializeVersion(magic: CordaSerializationMagic, target: SerializationContext.UseCase): Boolean {
			return true
		}

		override fun rpcClientSerializerFactory(context: SerializationContext) = throw UnsupportedOperationException()
		override fun rpcServerSerializerFactory(context: SerializationContext) = throw UnsupportedOperationException()
	}

	val serializationFactory = SerializationFactoryImpl().apply {
		registerScheme(AMQPInspectorSerializationScheme)
	}
	val context = AMQP_STORAGE_CONTEXT


	override fun validate(database: Database?): ValidationErrors? {
		return null
	}

	override fun getConfirmationMessage(): String? {
		return null
	}

	override fun setFileOpener(resourceAccessor: ResourceAccessor?) {
	}

	override fun setUp() {
	}


	override fun generateStatements(database: Database?): Array<SqlStatement> {
		return withSerializationEnv {

			if (database == null) {
				throw IllegalStateException("Cannot migrate tokens without owner as Liquibase failed to provide a suitable connection")
			}
			val selectStatement = """
            SELECT output_index, transaction_id, transaction_value 
            FROM fungible_token, node_transactions 
            WHERE holding_key IS NULL and node_transactions.tx_id = fungible_token.transaction_id
        """.trimIndent()
			val connection = (database.connection as JdbcConnection).wrappedConnection
			val preparedStatement = connection.prepareStatement(selectStatement)
			val resultSet = preparedStatement.executeQuery()
			val listOfUpdates = mutableListOf<Pair<StateRef, String>>()
			resultSet.use { rs ->
				while (rs.next()) {
					val outputIdx = rs.getInt(1)
					val txId = rs.getString(2)
					val txBytes = getBytes(database, resultSet)
					val signedTx: SignedTransaction = txBytes.deserialize(serializationFactory, AMQP_STORAGE_CONTEXT.withClassLoader(this.javaClass.classLoader).withoutCarpenter())
					val fungibleTokensOutRefs = signedTx.coreTransaction.outRefsOfType(FungibleToken::class.java)
					val tokenMatchingRef = fungibleTokensOutRefs.singleOrNull { it.ref.index == outputIdx }
					tokenMatchingRef?.state?.data?.holder?.owningKey?.toStringShort()?.let { ownerHash ->
						listOfUpdates.add(StateRef(SecureHash.parse(txId), outputIdx) to ownerHash)
					}
				}
			}

			listOfUpdates.map { (stateRef, holdingKeyHash) ->
				UpdateStatement(connection.catalog, connection.schema, "fungible_token")
					.setWhereClause("output_index=? AND transaction_id=?")
					.addNewColumnValue("holding_key", holdingKeyHash)
					.addWhereParameters(stateRef.index, stateRef.txhash.toString())
			}.toTypedArray()

		}
	}

}

fun getBytes(database: Database, resultSet: ResultSet): ByteArray {

	return if (database is PostgresDatabase) {
		// On PostgreSQL the column holds a large object (oid). The driver's ResultSet.getBlob() opens that large object
		// through its own large-object API, so the standard JDBC Blob API reads the same bytes without the SDK depending
		// on (and bundling) the PostgreSQL driver. The node's own driver, from its drivers directory, does the work.
		val blob = resultSet.getBlob("transaction_value")
		try {
			blob.binaryStream.use { it.readFully() }
		} finally {
			blob.free()
		}
	} else {
		resultSet.getBytes("transaction_value")
	}

}
private object AMQPInspectorSerializationScheme : AbstractAMQPSerializationScheme(emptyList()) {
	override fun canDeserializeVersion(magic: CordaSerializationMagic, target: SerializationContext.UseCase): Boolean {
		return magic == amqpMagic
	}

	override fun rpcClientSerializerFactory(context: SerializationContext) = throw UnsupportedOperationException()
	override fun rpcServerSerializerFactory(context: SerializationContext) = throw UnsupportedOperationException()
}


fun <T> withSerializationEnv(block: () -> T): T {
	val newEnv = if (_allEnabledSerializationEnvs.isEmpty()) {
		initialiseSerialization()
		true
	} else {
		false
	}
	var result: T? = null
	effectiveSerializationEnv.serializationFactory.withCurrentContext(effectiveSerializationEnv.storageContext.withClassLoader(FungibleToken::class.java.classLoader)) {
		result = block()
	}

	if (newEnv) {
		disableSerialization()
	}
	return result!!
}

private fun initialiseSerialization() {
	// Deserialise with the lenient carpenter as we only care for the AMQP field getters
	_inheritableContextSerializationEnv.set(
		SerializationEnvironment.with(
			SerializationFactoryImpl().apply {
				registerScheme(AMQPInspectorSerializationScheme)
			},
			p2pContext = AMQP_P2P_CONTEXT.withoutCarpenter(),
			storageContext = AMQP_STORAGE_CONTEXT.withoutCarpenter()
		))
}

private fun disableSerialization() {
	_inheritableContextSerializationEnv.set(null)
}
