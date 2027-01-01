package com.grainbroker.tracker
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.Text as MaterialText
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.room.*
import androidx.room.withTransaction
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "orders")
data class OrderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val orderDate: String,
    val customer: String,
    val grain: String,
    val brandMill: String,
    val bags: Int,
    val bagKg: Double,
    @ColumnInfo(name = "ratePerQuintal") val ratePerKg: Double,
    val deliveryStatus: String = "Pending",
    val notes: String = "",
    val lastUpdated: String,
    @ColumnInfo(defaultValue = "''") val millName: String = "",
    @ColumnInfo(defaultValue = "''") val brandName: String = "",
    @ColumnInfo(defaultValue = "''") val brandDetails: String = ""
) {
    private val cachedBrandLines: List<BrandLineRecord> by lazy(LazyThreadSafetyMode.NONE) {
        decodeBrandLines(brandDetails).ifEmpty {
            listOf(BrandLineRecord(brandName, bags, bagKg, ratePerKg, grain))
        }.map { if (it.grain.isBlank()) it.copy(grain = grain) else it }
    }
    val brandLines: List<BrandLineRecord> get() = cachedBrandLines
    private val cachedTotalKg: Double by lazy(LazyThreadSafetyMode.NONE) {
        brandLines.sumOf { it.bags * it.bagKg }
    }
    private val cachedAmount: Double by lazy(LazyThreadSafetyMode.NONE) {
        brandLines.sumOf { it.bags * it.bagKg * it.ratePerKg }
    }
    val totalKg: Double get() = cachedTotalKg
    val amount: Double get() = cachedAmount
}

@Entity(tableName = "truck_dispatches")
data class TruckDispatchEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val truckPlate: String,
    val driverPhone: String,
    val orderIds: String,
    val dispatchDate: String,
    val lastUpdated: String
)

@Entity(tableName = "payments", foreignKeys = [ForeignKey(entity = OrderEntity::class, parentColumns = ["id"], childColumns = ["orderId"], onDelete = ForeignKey.CASCADE)], indices = [Index("orderId")])
data class PaymentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val orderId: Long,
    val partyType: String, // CUSTOMER_RECEIPT or MILL_PAYMENT
    val partyName: String,
    val amount: Double,
    val paymentDate: String,
    val method: String,
    val note: String = "",
    val lastUpdated: String
)

@Dao
interface BrokerDao {
    @Query("SELECT * FROM orders ORDER BY orderDate DESC, id DESC")
    fun observeOrders(): kotlinx.coroutines.flow.Flow<List<OrderEntity>>
    @Query("SELECT * FROM orders WHERE id = :id")
    suspend fun getOrder(id: Long): OrderEntity?
    @Insert suspend fun insertOrder(order: OrderEntity): Long
    @Update suspend fun updateOrder(order: OrderEntity)
    @Delete suspend fun deleteOrder(order: OrderEntity)
    @Query("SELECT * FROM payments WHERE orderId = :orderId ORDER BY paymentDate DESC, id DESC")
    fun observePayments(orderId: Long): kotlinx.coroutines.flow.Flow<List<PaymentEntity>>
    @Query("SELECT * FROM payments ORDER BY paymentDate DESC, id DESC")
    fun observeAllPayments(): kotlinx.coroutines.flow.Flow<List<PaymentEntity>>
    @Insert suspend fun insertPayment(payment: PaymentEntity)
    @Query("SELECT * FROM truck_dispatches ORDER BY dispatchDate DESC, id DESC")
    fun observeTruckDispatches(): kotlinx.coroutines.flow.Flow<List<TruckDispatchEntity>>
    @Insert suspend fun insertTruckDispatch(dispatch: TruckDispatchEntity): Long
    @Query("DELETE FROM payments") suspend fun clearPayments()
    @Query("DELETE FROM truck_dispatches") suspend fun clearTruckDispatches()
    @Query("DELETE FROM orders") suspend fun clearOrders()
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertOrders(rows: List<OrderEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertPayments(rows: List<PaymentEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertTruckDispatches(rows: List<TruckDispatchEntity>)
    @Query("SELECT COALESCE(SUM(amount),0) FROM payments WHERE orderId=:id AND partyType='CUSTOMER_RECEIPT'")
    suspend fun received(id: Long): Double
    @Query("SELECT COALESCE(SUM(amount),0) FROM payments WHERE orderId=:id AND partyType='MILL_PAYMENT'")
    suspend fun paidToMill(id: Long): Double
}

@Database(entities = [OrderEntity::class, PaymentEntity::class, TruckDispatchEntity::class], version = 5, exportSchema = false)
abstract class BrokerDb : RoomDatabase() {
    abstract fun dao(): BrokerDao
    companion object {
        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Existing values were per quintal. Convert them to per kg without changing order totals.
                db.execSQL("UPDATE orders SET ratePerQuintal = ratePerQuintal / 100.0")
            }
        }
        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE orders ADD COLUMN millName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE orders ADD COLUMN brandName TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE orders SET millName = brandMill WHERE brandMill IS NOT NULL")
            }
        }
        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE orders ADD COLUMN brandDetails TEXT NOT NULL DEFAULT ''")
            }
        }
        private val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS truck_dispatches (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, truckPlate TEXT NOT NULL, driverPhone TEXT NOT NULL, orderIds TEXT NOT NULL, dispatchDate TEXT NOT NULL, lastUpdated TEXT NOT NULL)")
            }
        }
        @Volatile private var INSTANCE: BrokerDb? = null
        fun get(context: android.content.Context) = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, BrokerDb::class.java, "grain_broker.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5).build().also { INSTANCE = it }
        }
    }
}

data class BrandLineRecord(val brand: String, val bags: Int, val bagKg: Double, val ratePerKg: Double, val grain: String = "")

private data class PendingDeleteConfirmation(val title: String, val message: String, val action: () -> Unit)

private fun encodeBrandLines(lines: List<BrandLineRecord>): String = JSONArray().apply {
    lines.forEach { line ->
        put(JSONObject().put("brand", line.brand).put("bags", line.bags)
            .put("bagKg", line.bagKg).put("ratePerKg", line.ratePerKg).put("grain", line.grain))
    }
}.toString()

private fun decodeBrandLines(raw: String): List<BrandLineRecord> = try {
    val array = JSONArray(raw)
    (0 until array.length()).map { index ->
        val item = array.getJSONObject(index)
        BrandLineRecord(item.optString("brand"), item.optInt("bags"),
            item.optDouble("bagKg", 30.0), item.optDouble("ratePerKg"), item.optString("grain"))
    }.filter { it.bags > 0 && it.bagKg > 0 }
} catch (_: Exception) { emptyList() }

private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
private fun dateFromMillis(millis: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(millis))
private fun millisFromDate(value: String): Long = (SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }.parse(value)?.time) ?: System.currentTimeMillis()
private fun dateInRange(value: String, start: String?, end: String?): Boolean = (start == null || value >= start) && (end == null || value <= end)
private fun periodBounds(preset: String, customStart: String, customEnd: String): Pair<String?, String?> {
    if (preset == "All time") return null to null
    if (preset == "Custom range") return customStart to customEnd
    val cal = Calendar.getInstance()
    val end = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    when (preset) {
        "This month" -> cal.set(Calendar.DAY_OF_MONTH, 1)
        "Last 6 months" -> cal.add(Calendar.MONTH, -6)
        "Last year" -> cal.add(Calendar.YEAR, -1)
    }
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time) to end
}
private fun money(v: Double) = "₹" + "%,.2f".format(Locale("en","IN"), v)

fun shareBrokerData(context: android.content.Context, orders: List<OrderEntity>, payments: List<PaymentEntity>) {
    val customerReceipts = payments.filter { it.partyType == "CUSTOMER_RECEIPT" }
    val received = customerReceipts.sumOf { it.amount }
    val total = orders.sumOf { it.amount }
    val paymentsByOrder = payments.groupBy { it.orderId }
    val outstanding = orders.sumOf { order ->
        val orderReceipts = paymentsByOrder[order.id].orEmpty()
            .asSequence().filter { it.partyType == "CUSTOMER_RECEIPT" }.sumOf { it.amount }
        (order.amount - orderReceipts).coerceAtLeast(0.0)
    }
    val report = buildString {
        appendLine("GRAIN BROKER BUSINESS REPORT")
        appendLine("Generated: ${today()}")
        appendLine("--------------------------------")
        appendLine("Orders: ${orders.size}")
        appendLine("Total order value: ${money(total)}")
        appendLine("Payments: ${money(received)}")
        appendLine("Customer outstanding: ${money(outstanding)}")
        appendLine()
        appendLine("ORDER REGISTER")
        orders.sortedByDescending { it.orderDate }.forEach { order ->
            appendLine("--------------------------------")
            appendLine("Order #${order.id} | ${order.orderDate}")
            appendLine("Customer: ${order.customer}")
            appendLine("Grain: ${order.grain} | Mill: ${order.millName.ifBlank { order.brandMill.ifBlank { "-" } }}")
            order.brandLines.forEach { line ->
                appendLine("  ${line.grain.ifBlank { order.grain }} — ${line.brand}: ${line.bags} bags x ${line.bagKg} kg @ ${money(line.ratePerKg)}/kg")
            }
            appendLine("Total quantity: ${order.bags} bags = ${"%.2f".format(Locale.US, order.totalKg)} kg")
            appendLine("Amount: ${money(order.amount)}")
            appendLine("Delivery: ${order.deliveryStatus}")
            if (order.notes.isNotBlank()) appendLine("Notes: ${order.notes}")
            val orderPayments = paymentsByOrder[order.id].orEmpty().filter { it.partyType == "CUSTOMER_RECEIPT" }.sortedBy { it.paymentDate }
            if (orderPayments.isNotEmpty()) {
                appendLine("Payments:")
                orderPayments.forEach { p -> appendLine("  ${p.paymentDate} | ${p.partyType.replace("_", " ")} | ${money(p.amount)} | ${p.method}") }
            }
        }
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Grain Broker Report - ${today()}")
        putExtra(Intent.EXTRA_TEXT, report)
    }
    context.startActivity(Intent.createChooser(intent, "Share business data"))
}

private data class BrokerBackup(
    val orders: List<OrderEntity>,
    val payments: List<PaymentEntity>,
    val dispatches: List<TruckDispatchEntity>,
    val masterEntries: List<String>,
    val hiddenSuggestions: List<String>
)
private fun encodeBrokerBackup(
    orders: List<OrderEntity>, payments: List<PaymentEntity>, dispatches: List<TruckDispatchEntity>,
    masterEntries: List<String>, hiddenSuggestions: List<String>
): String {
    fun orderJson(o: OrderEntity) = JSONObject().apply {
        put("id",o.id); put("orderDate",o.orderDate); put("customer",o.customer); put("grain",o.grain)
        put("brandMill",o.brandMill); put("bags",o.bags); put("bagKg",o.bagKg); put("ratePerKg",o.ratePerKg)
        put("deliveryStatus",o.deliveryStatus); put("notes",o.notes); put("lastUpdated",o.lastUpdated)
        put("millName",o.millName); put("brandName",o.brandName); put("brandDetails",o.brandDetails)
    }
    fun paymentJson(p: PaymentEntity) = JSONObject().apply {
        put("id",p.id); put("orderId",p.orderId); put("partyType",p.partyType); put("partyName",p.partyName)
        put("amount",p.amount); put("paymentDate",p.paymentDate); put("method",p.method); put("note",p.note); put("lastUpdated",p.lastUpdated)
    }
    fun dispatchJson(d: TruckDispatchEntity) = JSONObject().apply {
        put("id",d.id); put("truckPlate",d.truckPlate); put("driverPhone",d.driverPhone); put("orderIds",d.orderIds)
        put("dispatchDate",d.dispatchDate); put("lastUpdated",d.lastUpdated)
    }
    return JSONObject().apply {
        put("format", "T_BROKER_TRACKER_BACKUP")
        put("version", 1)
        put("createdAt", today())
        put("orders", JSONArray().apply { orders.forEach { put(orderJson(it)) } })
        put("payments", JSONArray().apply { payments.forEach { put(paymentJson(it)) } })
        put("dispatches", JSONArray().apply { dispatches.forEach { put(dispatchJson(it)) } })
        put("masterEntries", JSONArray(masterEntries))
        put("hiddenSuggestions", JSONArray(hiddenSuggestions))
    }.toString(2)
}
private fun decodeBrokerBackup(raw: String): BrokerBackup {
    val root = JSONObject(raw)
    require(root.optString("format") == "T_BROKER_TRACKER_BACKUP") { "This is not a T's Broker Tracker backup." }
    require(root.optInt("version") == 1) { "Unsupported backup version." }
    fun array(key: String) = root.optJSONArray(key) ?: JSONArray()
    val orders = (0 until array("orders").length()).map { i ->
        val o = array("orders").getJSONObject(i)
        OrderEntity(
            id=o.getLong("id"), orderDate=o.getString("orderDate"), customer=o.getString("customer"),
            grain=o.getString("grain"), brandMill=o.optString("brandMill"), bags=o.getInt("bags"),
            bagKg=o.getDouble("bagKg"), ratePerKg=o.getDouble("ratePerKg"),
            deliveryStatus=o.optString("deliveryStatus","Pending"), notes=o.optString("notes"),
            lastUpdated=o.getString("lastUpdated"), millName=o.optString("millName"),
            brandName=o.optString("brandName"), brandDetails=o.optString("brandDetails")
        )
    }
    val payments = (0 until array("payments").length()).map { i ->
        val p=array("payments").getJSONObject(i)
        PaymentEntity(
            id=p.getLong("id"), orderId=p.getLong("orderId"), partyType=p.getString("partyType"),
            partyName=p.getString("partyName"), amount=p.getDouble("amount"), paymentDate=p.getString("paymentDate"),
            method=p.getString("method"), note=p.optString("note"), lastUpdated=p.getString("lastUpdated")
        )
    }
    val dispatches = (0 until array("dispatches").length()).map { i ->
        val d=array("dispatches").getJSONObject(i)
        TruckDispatchEntity(
            id=d.getLong("id"), truckPlate=d.getString("truckPlate"), driverPhone=d.getString("driverPhone"),
            orderIds=d.getString("orderIds"), dispatchDate=d.getString("dispatchDate"), lastUpdated=d.getString("lastUpdated")
        )
    }
    val orderIds = orders.map { it.id }.toSet()
    require(payments.all { it.orderId in orderIds }) { "Backup contains a payment linked to a missing order." }
    require(orders.map { it.id }.distinct().size == orders.size) { "Backup contains duplicate order IDs." }
    require(payments.map { it.id }.distinct().size == payments.size) { "Backup contains duplicate payment IDs." }
    require(dispatches.map { it.id }.distinct().size == dispatches.size) { "Backup contains duplicate dispatch IDs." }
    return BrokerBackup(
        orders, payments, dispatches,
        (0 until array("masterEntries").length()).map { array("masterEntries").getString(it) },
        (0 until array("hiddenSuggestions").length()).map { array("hiddenSuggestions").getString(it) }
    )
}

private val marathiUiText = mapOf(
    "Overview" to "आढावा", "Orders" to "ऑर्डर्स", "Payments" to "पेमेंट्स", "Mills" to "मिल्स",
    "Business overview" to "व्यवसायाचा आढावा", "Recent orders" to "अलीकडील ऑर्डर्स",
    "Displayed period" to "दर्शविलेला कालावधी", "All time" to "संपूर्ण कालावधी", "This month" to "या महिन्यात",
    "Last 6 months" to "मागील ६ महिने", "Last year" to "मागील वर्ष", "Custom range" to "सानुकूल कालावधी",
    "Select" to "निवडा", "Cancel" to "रद्द करा", "Close" to "बंद करा", "Done" to "पूर्ण",
    "Confirm" to "पुष्टी करा", "Save" to "जतन करा", "Search customer, grain or mill" to "ग्राहक, धान्य किंवा मिल शोधा",
    "Manage customers, grains, mills & brands" to "ग्राहक, धान्य, मिल आणि ब्रँड व्यवस्थापित करा",
    "Manage master data" to "मास्टर डेटा व्यवस्थापन", "New order" to "नवीन ऑर्डर", "Edit order" to "ऑर्डर संपादित करा",
    "Delete order" to "ऑर्डर हटवा", "Save order" to "ऑर्डर जतन करा", "Save changes" to "बदल जतन करा",
    "Grain and brand lines" to "धान्य आणि ब्रँड तपशील", "Add another grain / brand" to "आणखी धान्य / ब्रँड जोडा",
    "Brand name" to "ब्रँडचे नाव", "Grain name" to "धान्याचे नाव", "Add brand for mill and grain" to "मिल आणि धान्यासाठी ब्रँड जोडा",
    "Add grain for mill" to "मिलसाठी धान्य जोडा", "Add order for this mill" to "या मिलसाठी ऑर्डर जोडा",
    "Mill register" to "मिल नोंदवही", "Mill orders" to "मिल ऑर्डर्स", "Truck planning" to "ट्रक नियोजन",
    "Dispatched" to "पाठवलेले", "Pending" to "प्रलंबित", "Delivered" to "वितरित",
    "Only Pending orders are included. Dispatched and Delivered orders are excluded." to "फक्त प्रलंबित ऑर्डर्स समाविष्ट आहेत. पाठवलेल्या आणि वितरित ऑर्डर्स वगळल्या आहेत.",
    "Payments received" to "प्राप्त पेमेंट्स", "Transaction history" to "व्यवहार इतिहास", "Payment history" to "पेमेंट इतिहास",
    "Record payment" to "पेमेंट नोंदवा", "Add payment entry" to "पेमेंट नोंद जोडा", "Payment date" to "पेमेंट तारीख",
    "Amount (₹)" to "रक्कम (₹)", "Method (Cash / UPI / Bank)" to "पद्धत (रोख / UPI / बँक)",
    "Reference / note" to "संदर्भ / नोंद", "Delivery status" to "डिलिव्हरी स्थिती",
    "Save delivery status" to "डिलिव्हरी स्थिती जतन करा", "Order value:" to "ऑर्डर मूल्य:",
    "Payments received:" to "प्राप्त पेमेंट्स:", "Customer balance:" to "ग्राहक शिल्लक:",
    "Last order update:" to "ऑर्डरचे शेवटचे अद्यतन:", "Last updated:" to "शेवटचे अद्यतन:",
    "Payment:" to "पेमेंट:", "Delivery:" to "डिलिव्हरी:", "Mill:" to "मिल:",
    "Brands:" to "ब्रँड:", "Paid" to "भरले", "Partial" to "अंशतः भरले", "Unpaid" to "थकित",
    "Mark paid" to "पूर्ण भरले", "Truck licence plate" to "ट्रक क्रमांक", "Driver phone number" to "चालकाचा फोन क्रमांक",
    "Dispatch date" to "पाठवण्याची तारीख", "Compile a truck load" to "ट्रक लोड तयार करा",
    "Saved truck loads" to "जतन केलेले ट्रक लोड", "Save truck dispatch" to "ट्रक पाठवणी जतन करा",
    "No truck loads compiled yet." to "अजून कोणतेही ट्रक लोड तयार केलेले नाहीत.",
    "No mills recorded yet. Add an order and enter its mill name." to "अजून कोणतीही मिल नोंदलेली नाही. ऑर्डर जोडा आणि मिलचे नाव भरा.",
    "No mill orders available for truck planning." to "ट्रक नियोजनासाठी मिल ऑर्डर्स उपलब्ध नाहीत.",
    "Add" to "जोडा", "Delete permanently" to "कायमचे हटवा", "Remove" to "काढा",
    "Start date must be on or before end date." to "सुरुवातीची तारीख शेवटच्या तारखेच्या आधी किंवा त्याच दिवशी असावी.",
    "Export data" to "डेटा निर्यात", "Import data" to "डेटा आयात",
    "Replace app data?" to "अॅपमधील डेटा बदलायचा?", "Replace data" to "डेटा बदला",
    "Data transfer" to "डेटा हस्तांतरण", "Backup exported successfully." to "बॅकअप यशस्वीरीत्या निर्यात झाला.",
    "Backup imported successfully." to "बॅकअप यशस्वीरीत्या आयात झाला.",
    "Orders recorded" to "नोंदवलेल्या ऑर्डर्स", "All orders" to "सर्व ऑर्डर्स",
    "Total order value" to "एकूण ऑर्डर मूल्य", "Gross order value" to "एकूण व्यवहार मूल्य",
    "Received from customers" to "ग्राहकांकडून प्राप्त", "Customer outstanding" to "ग्राहकांकडील येणे",
    "Balance due" to "बाकी रक्कम", "Pending orders" to "प्रलंबित ऑर्डर्स",
    "Dispatched orders" to "पाठवलेल्या ऑर्डर्स", "pending" to "प्रलंबित",
    "Recent orders" to "अलीकडील ऑर्डर्स", "Total orders:" to "एकूण ऑर्डर्स:",
    "Pending:" to "प्रलंबित:", "Dispatched:" to "पाठवलेले:", "Delivered:" to "वितरित:",
    "Quantity:" to "प्रमाण:", "Total quantity:" to "एकूण प्रमाण:",
    "Total order value:" to "एकूण ऑर्डर मूल्य:", "Pending value:" to "प्रलंबित रक्कम:",
    "Dispatched value:" to "पाठवलेली रक्कम:", "Delivered value:" to "वितरित रक्कम:",
    "Total quantity" to "एकूण प्रमाण", "Total received:" to "एकूण प्राप्त:",
    "Payment entries:" to "पेमेंट नोंदी:", "By customer:" to "ग्राहकानुसार:",
    "Total outstanding:" to "एकूण येणे:", "Unpaid / partially paid orders:" to "न भरलेल्या / अंशतः भरलेल्या ऑर्डर्स:",
    "due" to "बाकी", "Awaiting dispatch" to "पाठवणीसाठी प्रतीक्षेत",
    "Pending quantity:" to "प्रलंबित प्रमाण:", "By mill:" to "मिलनुसार:",
    "Mill not specified" to "मिल नमूद केलेली नाही", "Orders:" to "ऑर्डर्स:",
    "Gross order value:" to "एकूण व्यवहार मूल्य:", "Order value:" to "ऑर्डर मूल्य:",
    "No mill specified" to "मिल नमूद केलेली नाही", "No brands recorded" to "ब्रँडची नोंद नाही",
    "total orders" to "एकूण ऑर्डर्स", "pending orders" to "प्रलंबित ऑर्डर्स",
    "pending tonnage" to "प्रलंबित वजन", "pending bags" to "प्रलंबित पोती",
    "No saved entries in this category." to "या प्रकारात कोणत्याही नोंदी जतन केलेल्या नाहीत.",
    "Each line has its own grain, brand, bag count and rate. The same brand name can therefore be used for different grains." to "प्रत्येक ओळीत स्वतंत्र धान्य, ब्रँड, पोत्यांची संख्या आणि दर असतो. त्यामुळे वेगवेगळ्या धान्यांसाठी एकच ब्रँड नाव वापरता येते.",
    "Register grains and brands separately for each mill. The same grain or brand name can be used by multiple mills without mixing their lists." to "प्रत्येक मिलसाठी धान्य आणि ब्रँड स्वतंत्रपणे नोंदवा. वेगवेगळ्या मिलमध्ये एकच धान्य किंवा ब्रँड नाव वापरले तरी त्यांच्या याद्या एकत्र होणार नाहीत.",
    "This permanently deletes the order and all payment entries linked to it. This cannot be undone." to "यामुळे ऑर्डर आणि त्याच्याशी संबंधित सर्व पेमेंट नोंदी कायमच्या हटवल्या जातील. ही कृती पूर्ववत करता येणार नाही.",
    "Unassigned dispatched orders" to "नियुक्त न केलेल्या पाठवलेल्या ऑर्डर्स",
    "No unassigned dispatched orders. Mark an order as Dispatched from its order details first." to "नियुक्त करण्यासाठी पाठवलेल्या ऑर्डर्स नाहीत. प्रथम ऑर्डरच्या तपशीलातून तिची स्थिती पाठवलेली अशी बदला.",
    "Select orders already marked Dispatched, then record the truck and driver details." to "आधीच पाठवलेली म्हणून चिन्हांकित केलेल्या ऑर्डर्स निवडा आणि ट्रक व चालकाची माहिती नोंदवा.",
    "No truck loads compiled yet." to "अजून कोणतेही ट्रक लोड तयार केलेले नाहीत.",
    "Saved truck loads" to "जतन केलेले ट्रक लोड", "Truck licence plate" to "ट्रक क्रमांक",
    "Driver phone number" to "चालकाचा फोन क्रमांक", "Payment entries" to "पेमेंट नोंदी",
    "Transaction history" to "व्यवहार इतिहास", "Payment" to "पेमेंट",
    "Share business data" to "व्यवसायाची माहिती शेअर करा",
    "Export failed:" to "निर्यात अयशस्वी:", "Import failed:" to "आयात अयशस्वी:",
    "English" to "इंग्रजी", "Marathi" to "मराठी", "Settings" to "सेटिंग्ज",
    "Language" to "भाषा", "More options" to "अधिक पर्याय"
)
private fun translateUiText(value: String, marathi: Boolean): String {
    if (!marathi) return value
    var translated = value
    marathiUiText.entries.sortedByDescending { it.key.length }.forEach { (english, local) ->
        translated = translated.replace(english, local)
    }
    translated = translated
        .replace(" bags", " पोती")
        .replace(" orders", " ऑर्डर्स")
        .replace(" kg", " किलो")
        .replace(" MT", " मेट्रिक टन")
    val devanagariDigits = charArrayOf('०','१','२','३','४','५','६','७','८','९')
    translated = translated.map { ch ->
        if (ch in '0'..'9') devanagariDigits[ch - '0'] else ch
    }.joinToString("")
    return translated
}

@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null
) {
    MaterialText(
        text = translateUiText(text, LocalMarathiUi.current),
        modifier = modifier,
        style = style,
        color = color,
        textAlign = textAlign
    )
}
private val LocalMarathiUi = androidx.compose.runtime.staticCompositionLocalOf { false }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = BrokerDb.get(this)
        val dao = db.dao()
        setContent { BrokerApp(dao, db) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrokerApp(dao: BrokerDao, db: BrokerDb) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val orders by dao.observeOrders().collectAsState(initial = emptyList())
    val allPayments by dao.observeAllPayments().collectAsState(initial = emptyList())
    var tab by remember { mutableStateOf(0) }
    val tabStateHolder = rememberSaveableStateHolder()
    var periodPreset by remember { mutableStateOf("All time") }
    var customStart by remember { mutableStateOf(today()) }
    var customEnd by remember { mutableStateOf(today()) }
    val (rangeStart, rangeEnd) = remember(periodPreset, customStart, customEnd) { periodBounds(periodPreset, customStart, customEnd) }
    val periodOrders = remember(orders, rangeStart, rangeEnd) { orders.filter { dateInRange(it.orderDate, rangeStart, rangeEnd) } }
    val periodPayments = remember(allPayments, rangeStart, rangeEnd) { allPayments.filter { dateInRange(it.paymentDate, rangeStart, rangeEnd) } }
    var darkMode by remember { mutableStateOf(context.getSharedPreferences("broker_settings", android.content.Context.MODE_PRIVATE).getBoolean("dark_mode", false)) }
    val suggestionPrefs = remember { context.getSharedPreferences("broker_suggestions", android.content.Context.MODE_PRIVATE) }
    val masterPrefs = remember { context.getSharedPreferences("broker_master_data", android.content.Context.MODE_PRIVATE) }
    val masterEntries = remember {
        mutableStateListOf<String>().apply { addAll(masterPrefs.getStringSet("entries", emptySet()).orEmpty()) }
    }
    fun persistMasterEntries() {
        masterPrefs.edit().putStringSet("entries", masterEntries.toSet()).apply()
    }
    // Snapshot mutable preference-backed entries. Using the mutable list itself as a
    // remember key prevents the derived catalogue from refreshing after an add/remove.
    val masterEntriesSnapshot = masterEntries.toList()
    val hiddenSuggestions = remember {
        mutableStateListOf<String>().apply { addAll(suggestionPrefs.getStringSet("hidden", emptySet()).orEmpty()) }
    }
    var pendingDeleteConfirmation by remember { mutableStateOf<PendingDeleteConfirmation?>(null) }
    val removeSuggestion: (String, String, String) -> Unit = { field, scopeKey, value ->
        val key = "$field|$scopeKey|$value"
        pendingDeleteConfirmation = PendingDeleteConfirmation(
            title = "Remove $value from autofill?",
            message = "This only hides this $field suggestion from autofill. Existing orders and business records will not be deleted.",
            action = {
                if (key !in hiddenSuggestions) {
                    hiddenSuggestions.add(key)
                    suggestionPrefs.edit().putStringSet("hidden", hiddenSuggestions.toSet()).apply()
                }
            }
        )
    }
    fun addMasterEntry(field: String, scopeKey: String, value: String) {
        val clean = value.trim()
        if (clean.isNotBlank()) {
            val entry = if (field == "Brand") {
                val parts = scopeKey.split("|", limit = 2)
                "Brand|${parts.getOrElse(0) { "" }}|${parts.getOrElse(1) { "" }}|$clean"
            } else "$field|$scopeKey|$clean"
            if (entry !in masterEntries) masterEntries.add(entry)
            hiddenSuggestions.remove(entry)
            suggestionPrefs.edit().putStringSet("hidden", hiddenSuggestions.toSet()).apply()
            persistMasterEntries()
        }
    }
    fun removeMasterEntry(entry: String) {
        val name = entry.substringAfterLast("|")
        pendingDeleteConfirmation = PendingDeleteConfirmation(
            title = "Delete $name from master data?",
            message = "This removes the saved master-data entry and hides it from autofill. Existing orders and payment records will remain unchanged.",
            action = {
                masterEntries.remove(entry)
                if (entry !in hiddenSuggestions) hiddenSuggestions.add(entry)
                suggestionPrefs.edit().putStringSet("hidden", hiddenSuggestions.toSet()).apply()
                persistMasterEntries()
            }
        )
    }
    fun masterValues(field: String, scopeKey: String = "") = masterEntries.mapNotNull { entry ->
        val parts = entry.split("|", limit = 3)
        if (parts.size == 3 && parts[0] == field && parts[1] == scopeKey) parts[2] else null
    }
    fun visibleSuggestions(field: String, scopeKey: String, values: List<String>) =
        values.filter { "$field|$scopeKey|$it" !in hiddenSuggestions }
    fun saveOrderMasterData(order: OrderEntity) {
        val mill = order.millName.ifBlank { order.brandMill }.trim()
        if (mill.isBlank()) return
        order.brandLines.forEach { line ->
            val grain = line.grain.ifBlank { order.grain }.trim()
            val brand = line.brand.trim()
            if (grain.isNotBlank()) addMasterEntry("Grain", mill, grain)
            if (grain.isNotBlank() && brand.isNotBlank()) addMasterEntry("Brand", "$mill|$grain", brand)
        }
    }
    fun restoreOrderSuggestions(order: OrderEntity) {
        val keys = buildSet {
            add("Customer||" + order.customer)
            order.grain.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { add("Grain||" + it) }
            val mill = order.millName.ifBlank { order.brandMill }
            add("Mill||" + mill)
            order.brandLines.forEach { add("Brand|" + mill + "|" + (it.grain.ifBlank { order.grain }) + "|" + it.brand) }
        }
        hiddenSuggestions.removeAll { it in keys }
        suggestionPrefs.edit().putStringSet("hidden", hiddenSuggestions.toSet()).apply()
    }
    var showAdd by remember { mutableStateOf(false) }
    var showMasterData by remember { mutableStateOf(false) }
    var selectedMillForEntry by remember { mutableStateOf("") }
    val millNames = remember(orders) { orders.map { it.millName.ifBlank { it.brandMill } }.filter { it.isNotBlank() }.distinct().sorted() }
    val brandsByMillGrain = remember(orders) {
        orders.flatMap { order ->
            val mill = order.millName.ifBlank { order.brandMill }
            order.brandLines.map { line -> Triple(mill, line.grain.ifBlank { order.grain }, line.brand) }
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() && it.third.isNotBlank() }
            .groupBy({ it.first }, { it.second to it.third })
            .mapValues { (_, pairs) -> pairs.groupBy({ it.first }, { it.second }).mapValues { it.value.distinct().sorted() } }
    }
    val masterBrandsByMillGrain = remember(masterEntriesSnapshot) {
        masterEntriesSnapshot.mapNotNull { entry ->
            val p = entry.split("|", limit = 4)
            if (p.size == 4 && p[0] == "Brand" && p[1].isNotBlank() && p[2].isNotBlank() && p[3].isNotBlank()) Triple(p[1], p[2], p[3]) else null
        }.groupBy({ it.first }, { it.second to it.third })
            .mapValues { (_, pairs) -> pairs.groupBy({ it.first }, { it.second }).mapValues { it.value.distinct().sorted() } }
    }
    val availableBrandsByMillGrain = remember(brandsByMillGrain, masterBrandsByMillGrain) {
        (brandsByMillGrain.keys + masterBrandsByMillGrain.keys).associateWith { mill ->
            val a = brandsByMillGrain[mill].orEmpty()
            val b = masterBrandsByMillGrain[mill].orEmpty()
            (a.keys + b.keys).associateWith { grain -> (a[grain].orEmpty() + b[grain].orEmpty()).distinct().sorted() }
        }
    }
    val masterGrainsByMill = remember(masterEntriesSnapshot) {
        masterEntriesSnapshot.mapNotNull { entry ->
            val parts = entry.split("|", limit = 3)
            if (parts.size == 3 && parts[0] == "Grain" && parts[1].isNotBlank() && parts[2].isNotBlank()) parts[1].trim() to parts[2].trim() else null
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.distinct().sorted() }
    }
    // Keep grain registration independent of brand registration. A grain must be
    // selectable even before its first brand has been added.
    val orderGrainsByMill = remember(orders) {
        orders.flatMap { order ->
            val mill = order.millName.ifBlank { order.brandMill }.trim()
            order.brandLines.map { line -> mill to line.grain.ifBlank { order.grain }.trim() }
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, grains) -> grains.distinct().sorted() }
    }
    val grainsByMill = remember(availableBrandsByMillGrain, masterGrainsByMill, orderGrainsByMill) {
        val allMills = availableBrandsByMillGrain.keys + masterGrainsByMill.keys + orderGrainsByMill.keys
        allMills.associateWith { mill ->
            (availableBrandsByMillGrain[mill].orEmpty().keys +
                masterGrainsByMill[mill].orEmpty() +
                orderGrainsByMill[mill].orEmpty()).distinct().sorted()
        }
    }
    val knownMills = remember(millNames, masterEntriesSnapshot, grainsByMill) {
        (millNames + masterValues("Mill") + grainsByMill.keys).map { it.trim() }
            .filter { it.isNotBlank() }.distinct().sorted()
    }
    // Payment status is lifetime-to-date and independent of the global date filter.
    val receivedByOrder = remember(allPayments) {
        allPayments.asSequence().filter { it.partyType == "CUSTOMER_RECEIPT" }
            .groupBy { it.orderId }.mapValues { (_, rows) -> rows.sumOf { it.amount } }
    }
    var selected by remember { mutableStateOf<OrderEntity?>(null) }
    var editing by remember { mutableStateOf<OrderEntity?>(null) }
    var marathi by remember { mutableStateOf(context.getSharedPreferences("broker_settings", android.content.Context.MODE_PRIVATE).getBoolean("marathi_ui", false)) }
    var overviewMenuExpanded by remember { mutableStateOf(false) }
    var pendingImport by remember { mutableStateOf<BrokerBackup?>(null) }
    var importMessage by remember { mutableStateOf<String?>(null) }
    val dispatches by dao.observeTruckDispatches().collectAsState(initial = emptyList())
    val createBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val json = encodeBrokerBackup(orders, allPayments, dispatches, masterEntries.toList(), hiddenSuggestions.toList())
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(json) }
                        ?: throw IllegalStateException("Could not open the selected backup file.")
                    importMessage = "Backup exported successfully."
                } catch (e: Exception) {
                    importMessage = "Export failed: ${e.message ?: "unknown error"}"
                }
            }
        }
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val json = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("Could not read the selected file.")
                    pendingImport = decodeBrokerBackup(json)
                } catch (e: Exception) {
                    importMessage = "Import failed: ${e.message ?: "invalid backup file"}"
                }
            }
        }
    }

    val baseColors = if (darkMode) darkColorScheme() else lightColorScheme()
    val polishedColors = baseColors.copy(
        primary = if (darkMode) androidx.compose.ui.graphics.Color(0xFFB7C8D8) else androidx.compose.ui.graphics.Color(0xFF334E68),
        secondary = if (darkMode) androidx.compose.ui.graphics.Color(0xFF9FB3C8) else androidx.compose.ui.graphics.Color(0xFF627D98),
        surfaceVariant = if (darkMode) androidx.compose.ui.graphics.Color(0xFF293541) else androidx.compose.ui.graphics.Color(0xFFF1F4F7)
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalMarathiUi provides marathi) {
    MaterialTheme(colorScheme = polishedColors, shapes = Shapes(
        extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
        small = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        medium = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        large = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(24.dp)
    )) {
    val appBarScrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior(rememberTopAppBarState())
    Scaffold(
        modifier = Modifier.nestedScroll(appBarScrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                scrollBehavior = appBarScrollBehavior,
                title = { Text("T's Broker Tracker", style = MaterialTheme.typography.titleMedium) },
                actions = {
                    IconButton(onClick = { darkMode = !darkMode; context.getSharedPreferences("broker_settings", android.content.Context.MODE_PRIVATE).edit().putBoolean("dark_mode", darkMode).apply() }) {
                        Icon(if (darkMode) Icons.Default.LightMode else Icons.Default.DarkMode, contentDescription = "Toggle dark mode")
                    }
                    if (tab == 0) {
                        Box {
                            IconButton(onClick = { overviewMenuExpanded = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = translateUiText("More options", marathi))
                            }
                            DropdownMenu(
                                expanded = overviewMenuExpanded,
                                onDismissRequest = { overviewMenuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Export data") },
                                    leadingIcon = { Icon(Icons.Default.FileUpload, contentDescription = null) },
                                    onClick = {
                                        overviewMenuExpanded = false
                                        createBackup.launch("T_Broker_Tracker_Backup_${today()}.json")
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Import data") },
                                    leadingIcon = { Icon(Icons.Default.FileDownload, contentDescription = null) },
                                    onClick = {
                                        overviewMenuExpanded = false
                                        openBackup.launch(arrayOf("application/json", "text/json", "text/plain"))
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(if (marathi) "English" else "Marathi") },
                                    leadingIcon = { Icon(Icons.Default.Language, contentDescription = null) },
                                    onClick = {
                                        overviewMenuExpanded = false
                                        marathi = !marathi
                                        context.getSharedPreferences("broker_settings", android.content.Context.MODE_PRIVATE).edit().putBoolean("marathi_ui", marathi).apply()
                                    }
                                )
                            }
                        }
                    }
                    IconButton(onClick = { shareBrokerData(context, orders, allPayments) }) {
                        Icon(Icons.Default.Share, contentDescription = "Share business data")
                    }
                }
            )
        },
        floatingActionButton = {
            if (tab == 1 || tab == 3) FloatingActionButton(onClick = { selectedMillForEntry = ""; showAdd = true }) { Icon(Icons.Default.Add, "Add order") }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.Default.Dashboard, null) }, label = { Text("Overview") })
                NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.ReceiptLong, null) }, label = { Text("Orders") })
                NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.AccountBalanceWallet, null) }, label = { Text("Payments") })
                NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Icon(Icons.Default.Factory, null) }, label = { Text("Mills") })
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp)) {
            PeriodFilter(periodPreset, { periodPreset = it }, customStart, { customStart = it }, customEnd, { customEnd = it })
            Spacer(Modifier.height(8.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                tabStateHolder.SaveableStateProvider(tab) {
                    when (tab) {
                        0 -> Dashboard(periodOrders, periodPayments)
                        1 -> OrdersScreen(
                            periodOrders,
                            receivedByOrder,
                            onSelect = { selected = it },
                            onManageMasterData = { showMasterData = true },
                            onMarkPaid = { order, due ->
                                scope.launch {
                                    dao.insertPayment(PaymentEntity(
                                        orderId = order.id,
                                        partyType = "CUSTOMER_RECEIPT",
                                        partyName = order.customer,
                                        amount = due,
                                        paymentDate = today(),
                                        method = "Quick mark paid",
                                        note = "Full outstanding balance marked paid from order list",
                                        lastUpdated = today()
                                    ))
                                }
                            }
                        )
                        2 -> PaymentsScreen(periodOrders, periodPayments)
                        3 -> MillScreen(periodOrders, dao, rangeStart, rangeEnd, onAddForMill = { mill -> selectedMillForEntry = mill; showAdd = true })
                    }
                }
            }
        }
    }
    if (showAdd) AddOrderDialog(
        onDismiss = { showAdd = false },
        customers = visibleSuggestions("Customer", "", (orders.map { it.customer } + masterValues("Customer")).distinct().sorted()),
        mills = visibleSuggestions("Mill", "", knownMills),
        grainsByMill = grainsByMill.mapValues { (mill, grains) -> visibleSuggestions("Grain", mill, grains) },
        brandsByMillGrain = availableBrandsByMillGrain.mapValues { (mill, grainMap) ->
            grainMap.mapValues { (grain, brands) -> visibleSuggestions("Brand", "$mill|$grain", brands) }
        },
        onRemoveSuggestion = removeSuggestion,
        presetMill = selectedMillForEntry,
        onSave = { newOrders -> scope.launch { newOrders.firstOrNull()?.let { saveOrderMasterData(it); restoreOrderSuggestions(it); dao.insertOrder(it) }; showAdd = false; selectedMillForEntry = "" } }
    )
    if (showMasterData) {
        MasterDataDialog(
            entries = masterEntries.toList(),
            mills = knownMills,
            brandsByMillGrain = availableBrandsByMillGrain,
            grainsByMill = grainsByMill,
            onAdd = ::addMasterEntry,
            onRemove = ::removeMasterEntry,
            onDismiss = { showMasterData = false }
        )
    }
    editing?.let { order ->
        AddOrderDialog(initialOrder = order,
            customers = visibleSuggestions("Customer", "", (orders.map { it.customer } + masterValues("Customer")).distinct().sorted()),
            mills = visibleSuggestions("Mill", "", (millNames + masterValues("Mill")).distinct().sorted()),
            grainsByMill = grainsByMill.mapValues { (mill, grains) -> visibleSuggestions("Grain", mill, grains) },
            brandsByMillGrain = availableBrandsByMillGrain.mapValues { (mill, grainMap) ->
                grainMap.mapValues { (grain, brands) -> visibleSuggestions("Brand", "$mill|$grain", brands) }
            },
            onRemoveSuggestion = removeSuggestion,
            onDismiss = { editing = null },
            onSave = { updatedOrders -> scope.launch { updatedOrders.firstOrNull()?.let { saveOrderMasterData(it); restoreOrderSuggestions(it); dao.updateOrder(it) }; editing = null } })
    }
    selected?.let { order ->
        OrderDetailDialog(order, dao, onDismiss = { selected = null },
            onEdit = { editing = it; selected = null },
            onDelete = { scope.launch { dao.deleteOrder(it); selected = null } })
    }
    pendingImport?.let { backup ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("Replace app data?") },
            text = { Text("This backup contains ${backup.orders.size} orders, ${backup.payments.size} payments and ${backup.dispatches.size} truck dispatches. Importing will replace all current records and master-data suggestions on this device. Export a current backup first if you may need the existing data.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingImport = null
                    scope.launch {
                        try {
                            db.withTransaction {
                                dao.clearPayments()
                                dao.clearTruckDispatches()
                                dao.clearOrders()
                                if (backup.orders.isNotEmpty()) dao.insertOrders(backup.orders)
                                if (backup.payments.isNotEmpty()) dao.insertPayments(backup.payments)
                                if (backup.dispatches.isNotEmpty()) dao.insertTruckDispatches(backup.dispatches)
                            }
                            masterEntries.clear()
                            masterEntries.addAll(backup.masterEntries)
                            hiddenSuggestions.clear()
                            hiddenSuggestions.addAll(backup.hiddenSuggestions)
                            masterPrefs.edit().putStringSet("entries", backup.masterEntries.toSet()).apply()
                            suggestionPrefs.edit().putStringSet("hidden", backup.hiddenSuggestions.toSet()).apply()
                            importMessage = "Backup imported successfully."
                        } catch (e: Exception) {
                            importMessage = "Import failed: ${e.message ?: "unknown error"}"
                        }
                    }
                }) { Text("Replace data") }
            },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("Cancel") } }
        )
    }
    importMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { importMessage = null },
            title = { Text("Data transfer") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { importMessage = null }) { Text("OK") } }
        )
    }

    pendingDeleteConfirmation?.let { confirmation ->
        AlertDialog(
            onDismissRequest = { pendingDeleteConfirmation = null },
            title = { Text(confirmation.title) },
            text = { Text(confirmation.message) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteConfirmation = null
                        confirmation.action()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteConfirmation = null }) { Text("Cancel") }
            }
        )
    }
    }
    }
}

private data class OrderSearchEntry(
    val order: OrderEntity,
    val customer: String,
    val grain: String,
    val mill: String,
    val brand: String
)

@Composable
fun OrdersScreen(
    orders: List<OrderEntity>,
    receivedByOrder: Map<Long, Double>,
    onSelect: (OrderEntity) -> Unit,
    onManageMasterData: () -> Unit,
    onMarkPaid: (OrderEntity, Double) -> Unit
) {
    var search by rememberSaveable { mutableStateOf("") }
    var menuExpanded by remember { mutableStateOf(false) }
    val searchableOrders = remember(orders) {
        orders.map { order ->
            OrderSearchEntry(
                order = order,
                customer = order.customer.lowercase(Locale.ROOT),
                grain = order.grain.lowercase(Locale.ROOT),
                mill = (order.millName.ifBlank { order.brandMill }).lowercase(Locale.ROOT),
                brand = order.brandName.lowercase(Locale.ROOT)
            )
        }
    }
    val query = search.trim().lowercase(Locale.ROOT)
    val filteredOrders = remember(query, searchableOrders) {
        if (query.isEmpty()) searchableOrders.map { it.order }
        else searchableOrders.asSequence()
            .filter { it.customer.contains(query) || it.grain.contains(query) || it.mill.contains(query) || it.brand.contains(query) }
            .map { it.order }
            .toList()
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            OutlinedTextField(
                value = search,
            onValueChange = { search = it },
            label = { Text("Search customer, grain or mill") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Orders menu")
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Manage customers, grains, mills & brands") },
                        leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null) },
                        onClick = { menuExpanded = false; onManageMasterData() }
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(filteredOrders, key = { it.id }, contentType = { "order" }) { order ->
                OrderCard(order, receivedByOrder[order.id] ?: 0.0, onClick = { onSelect(order) }, onMarkPaid = { due -> onMarkPaid(order, due) })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeriodFilter(preset: String, onPresetChange: (String) -> Unit, startDate: String, onStartDateChange: (String) -> Unit, endDate: String, onEndDateChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text("Displayed period", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("All time", "This month", "Last 6 months", "Last year", "Custom range").forEach { option ->
                FilterChip(selected = preset == option, onClick = { onPresetChange(option) }, label = { Text(option) })
            }
        }
        if (preset == "Custom range") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { DateField("From", startDate, onStartDateChange) }
                Box(Modifier.weight(1f)) { DateField("To", endDate, onEndDateChange) }
            }
            if (startDate > endDate) Text("Start date must be on or before end date.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateField(label: String, value: String, onValueChange: (String) -> Unit) {
    var showPicker by remember { mutableStateOf(false) }
    OutlinedTextField(value = value, onValueChange = {}, readOnly = true, label = { Text(label) },
        trailingIcon = { IconButton(onClick = { showPicker = true }) { Icon(Icons.Default.CalendarMonth, contentDescription = "Choose $label") } },
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), singleLine = true)
    if (showPicker) {
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = millisFromDate(value))
        DatePickerDialog(onDismissRequest = { showPicker = false },
            confirmButton = { TextButton(onClick = { pickerState.selectedDateMillis?.let { onValueChange(dateFromMillis(it)) }; showPicker = false }) { Text("Select") } },
            dismissButton = { TextButton(onClick = { showPicker = false }) { Text("Cancel") } }) { DatePicker(state = pickerState) }
    }
}
@Composable
fun Dashboard(orders: List<OrderEntity>, payments: List<PaymentEntity>) {
    var selectedOverview by remember { mutableStateOf<String?>(null) }
    val pending = remember(orders) { orders.filter { it.deliveryStatus == "Pending" } }
    val dispatched = remember(orders) { orders.filter { it.deliveryStatus == "Dispatched" } }
    val delivered = remember(orders) { orders.filter { it.deliveryStatus == "Delivered" } }
    val receipts = remember(payments) { payments.filter { it.partyType == "CUSTOMER_RECEIPT" } }
    val receivedByOrder = remember(receipts) { receipts.groupBy { it.orderId }.mapValues { (_, rows) -> rows.sumOf { it.amount } } }
    val totalValue = remember(orders) { orders.sumOf { it.amount } }
    val totalReceived = remember(receipts) { receipts.sumOf { it.amount } }
    val outstanding = remember(orders, receipts) { orders.sumOf { (it.amount - (receivedByOrder[it.id] ?: 0.0)).coerceAtLeast(0.0) } }
    val totalKg = remember(orders) { orders.sumOf { it.totalKg } }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Business overview", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OverviewTile("Orders recorded", orders.size.toString(), "All orders", Modifier.weight(1f)) { selectedOverview = "Orders recorded" }
            OverviewTile("Total order value", money(totalValue), "Gross order value", Modifier.weight(1f)) { selectedOverview = "Total order value" }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OverviewTile("Payments", money(totalReceived), "Received from customers", Modifier.weight(1f)) { selectedOverview = "Payments" }
            OverviewTile("Customer outstanding", money(outstanding), "Balance due", Modifier.weight(1f)) { selectedOverview = "Customer outstanding" }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OverviewTile("Pending orders", pending.size.toString(), "%.2f MT pending".format(Locale.US, pending.sumOf { it.totalKg } / 1000.0), Modifier.weight(1f)) { selectedOverview = "Pending orders" }
            OverviewTile("Dispatched orders", dispatched.size.toString(), "%.2f MT dispatched".format(Locale.US, dispatched.sumOf { it.totalKg } / 1000.0), Modifier.weight(1f)) { selectedOverview = "Dispatched orders" }
        }
        Spacer(Modifier.height(12.dp))
        Text("Recent orders", style = MaterialTheme.typography.titleMedium)
        orders.take(5).forEach { Text("• ${it.customer} — ${it.grain}, ${it.bags} bags — ${it.orderDate}") }
        Spacer(Modifier.height(12.dp))
    }

    selectedOverview?.let { section ->
        val details: List<String> = when (section) {
            "Orders recorded" -> buildList {
                add("Total orders: ${orders.size}")
                add("Pending: ${pending.size} • Dispatched: ${dispatched.size} • Delivered: ${delivered.size}")
                add("Quantity: ${orders.sumOf { it.bags }} bags • ${"%.2f".format(Locale.US, totalKg / 1000.0)} MT")
                add("Total order value: ${money(totalValue)}")
                add("Recent orders:")
                orders.take(8).forEach { add("#${it.id} • ${it.customer} • ${it.grain} • ${it.bags} bags • ${it.deliveryStatus}") }
            }
            "Total order value" -> listOf(
                "Gross order value: ${money(totalValue)}",
                "Pending value: ${money(pending.sumOf { it.amount })}",
                "Dispatched value: ${money(dispatched.sumOf { it.amount })}",
                "Delivered value: ${money(delivered.sumOf { it.amount })}",
                "Total quantity: ${"%.2f".format(Locale.US, totalKg / 1000.0)} MT"
            )
            "Payments" -> buildList {
                add("Total received: ${money(totalReceived)}")
                add("Payment entries: ${receipts.size}")
                add("By customer:")
                receipts.groupBy { it.partyName }.mapValues { (_, rows) -> rows.sumOf { it.amount } }
                    .entries.sortedByDescending { it.value }.take(8).forEach { add("${it.key}: ${money(it.value)}") }
            }
            "Customer outstanding" -> buildList {
                add("Total outstanding: ${money(outstanding)}")
                add("Unpaid / partially paid orders:")
                orders.map { it to (it.amount - (receivedByOrder[it.id] ?: 0.0)).coerceAtLeast(0.0) }
                    .filter { it.second > 0.0 }.sortedByDescending { it.second }.take(10)
                    .forEach { (order, due) -> add("#${order.id} • ${order.customer} • ${money(due)} due") }
            }
            "Awaiting dispatch", "Pending orders" -> buildList {
                add("Pending orders: ${pending.size}")
                add("Pending quantity: ${pending.sumOf { it.bags }} bags • ${"%.2f".format(Locale.US, pending.sumOf { it.totalKg } / 1000.0)} MT")
                add("By mill:")
                pending.groupBy { it.millName.ifBlank { it.brandMill }.ifBlank { "Mill not specified" } }
                    .entries.sortedByDescending { it.value.sumOf { order -> order.totalKg } }
                    .forEach { (mill, rows) -> add("$mill: ${rows.size} orders • ${"%.2f".format(Locale.US, rows.sumOf { it.totalKg } / 1000.0)} MT") }
                add("Orders:")
                pending.take(12).forEach { add("#${it.id} • ${it.customer} • ${it.grain} • ${it.bags} bags") }
            }
            "Dispatched orders" -> buildList {
                add("Dispatched orders: ${dispatched.size}")
                add("Dispatched quantity: ${dispatched.sumOf { it.bags }} bags • ${"%.2f".format(Locale.US, dispatched.sumOf { it.totalKg } / 1000.0)} MT")
                add("By mill:")
                dispatched.groupBy { it.millName.ifBlank { it.brandMill }.ifBlank { "Mill not specified" } }
                    .forEach { (mill, rows) -> add("$mill: ${rows.size} orders • ${"%.2f".format(Locale.US, rows.sumOf { it.totalKg } / 1000.0)} MT") }
                add("Orders:")
                dispatched.take(12).forEach { add("#${it.id} • ${it.customer} • ${it.grain} • ${it.bags} bags") }
            }
            else -> emptyList()
        }
        AlertDialog(
            onDismissRequest = { selectedOverview = null },
            title = { Text(section) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    details.forEach { Text(it, modifier = Modifier.padding(vertical = 3.dp)) }
                }
            },
            confirmButton = { TextButton(onClick = { selectedOverview = null }) { Text("Close") } }
        )
    }
}

@Composable
private fun OverviewTile(title: String, value: String, subtitle: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, modifier = modifier.padding(vertical = 4.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(value, style = MaterialTheme.typography.titleLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun OrderCard(order: OrderEntity, received: Double, onClick: () -> Unit, onMarkPaid: (Double) -> Unit) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("#${order.id}  ${order.customer}", style = MaterialTheme.typography.titleMedium)
                Text(order.orderDate, style = MaterialTheme.typography.bodySmall)
            }
            Text("${order.grain} • ${order.millName.ifBlank { order.brandMill.ifBlank { "No mill specified" } }}")
            Text("Brands: " + order.brandLines.joinToString { "${it.brand} (${it.bags} bags)" })
            Text("${order.bags} bags • ${"%.1f".format(Locale.US, order.totalKg)} kg  |  ${money(order.amount)}")
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("Payment: " + when { received >= order.amount -> "Paid"; received > 0 -> "Partial"; else -> "Unpaid" })
                Text("Delivery: ${order.deliveryStatus}")
            }
            Text("Last updated: ${order.lastUpdated}", style = MaterialTheme.typography.bodySmall)
            val due = (order.amount - received).coerceAtLeast(0.0)
            Button(onClick = { onMarkPaid(due) }, enabled = due > 0.009, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text(if (due > 0.009) "Mark paid • ${money(due)}" else "Paid")
            }
        }
    }
}

private data class BrandOrderLine(
    var grain: String = "",
    var brand: String = "",
    var bags: String = "",
    var bagKg: String = "30",
    var rate: String = ""
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddOrderDialog(customers: List<String>, mills: List<String>, grainsByMill: Map<String, List<String>>, brandsByMillGrain: Map<String, Map<String, List<String>>>, onRemoveSuggestion: (String, String, String) -> Unit, onDismiss: () -> Unit, onSave: (List<OrderEntity>) -> Unit, initialOrder: OrderEntity? = null, presetMill: String = "") {
    var date by remember(initialOrder?.id) { mutableStateOf(initialOrder?.orderDate ?: today()) }
    var customer by remember(initialOrder?.id) { mutableStateOf(initialOrder?.customer ?: "") }
    var mill by remember(initialOrder?.id) { mutableStateOf(initialOrder?.millName?.ifBlank { initialOrder.brandMill } ?: presetMill) }
    var notes by remember(initialOrder?.id) { mutableStateOf(initialOrder?.notes ?: "") }
    val grainNames = remember(grainsByMill, mill) { grainsByMill[mill].orEmpty() }
    val lines = remember(initialOrder?.id) {
        val existing = initialOrder?.brandLines.orEmpty()
        mutableStateListOf<BrandOrderLine>().apply {
            if (existing.isEmpty()) add(BrandOrderLine())
            else existing.forEach { add(BrandOrderLine(it.grain, it.brand, it.bags.toString(),
                if (it.bagKg % 1.0 == 0.0) it.bagKg.toInt().toString() else it.bagKg.toString(),
                it.ratePerKg.toString())) }
        }
    }
    val valid = customer.isNotBlank() && mill.isNotBlank() && lines.isNotEmpty() &&
        lines.all { it.grain.isNotBlank() && it.brand.isNotBlank() &&
            (it.bags.toIntOrNull() ?: 0) > 0 && (it.bagKg.toDoubleOrNull() ?: 0.0) > 0 &&
            (it.rate.toDoubleOrNull() ?: -1.0) >= 0 }
    val validationMessage = when {
        customer.isBlank() -> "Enter a customer name."
        mill.isBlank() -> "Enter or select a mill."
        lines.any { it.grain.isBlank() } -> "Select a grain for every brand line."
        lines.any { it.brand.isBlank() } -> "Select or enter a brand for every grain."
        lines.any { (it.bags.toIntOrNull() ?: 0) <= 0 } -> "Enter a valid number of bags for every line."
        lines.any { (it.bagKg.toDoubleOrNull() ?: 0.0) <= 0 } -> "Enter a valid bag weight."
        lines.any { (it.rate.toDoubleOrNull() ?: -1.0) < 0 } -> "Enter a valid rate per kg (zero is allowed)."
        else -> ""
    }

    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (initialOrder == null) "New order" else "Edit order #${initialOrder.id}") },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                DateField("Order date", date) { date = it }
                SuggestionField("Customer name", customer, customers, onRemove = { onRemoveSuggestion("Customer", "", it) }) { customer = it }
                SuggestionField("Mill", mill, mills, onRemove = { onRemoveSuggestion("Mill", "", it) }) { selectedMill ->
                    if (selectedMill != mill) {
                        mill = selectedMill
                        lines.indices.forEach { index ->
                            val current = lines[index]
                            val allowedGrains = grainsByMill[selectedMill].orEmpty().toSet()
                        val allowedBrands = brandsByMillGrain[selectedMill].orEmpty()
                        lines[index] = if (current.grain in allowedGrains) {
                            current.copy(brand = current.brand.takeIf { it in allowedBrands[current.grain].orEmpty() }.orEmpty())
                        } else current.copy(grain = "", brand = "")
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Grain and brand lines", style = MaterialTheme.typography.titleSmall)
                Text("Each line has its own grain, brand, bag count and rate. The same brand name can therefore be used for different grains.", style = MaterialTheme.typography.bodySmall)
                lines.forEachIndexed { index, line ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text("Item ${index + 1}", style = MaterialTheme.typography.labelLarge)
                            if (lines.size > 1) IconButton(onClick = { lines.removeAt(index) }) {
                                Icon(Icons.Default.RemoveCircleOutline, contentDescription = "Remove item")
                            }
                        }
                        SuggestionField("Grain from $mill", line.grain, grainNames, onRemove = { onRemoveSuggestion("Grain", mill, it) }) { selectedGrain ->
                            lines[index] = lines[index].copy(grain = selectedGrain, brand = "")
                        }
                        SuggestionField("Brand for this grain", line.brand, brandsByMillGrain[mill]?.get(line.grain).orEmpty(),
                            onRemove = { onRemoveSuggestion("Brand", "$mill|${line.grain}", it) }) {
                            lines[index] = lines[index].copy(brand = it)
                        }
                        Field("Number of bags", line.bags) { lines[index] = lines[index].copy(bags = it) }
                        Field("Bag weight in kg", line.bagKg) { lines[index] = lines[index].copy(bagKg = it) }
                        Field("Rate per kg (₹)", line.rate) { lines[index] = lines[index].copy(rate = it) }
                    }
                    if (index < lines.lastIndex) HorizontalDivider()
                }
                OutlinedButton(onClick = { lines.add(BrandOrderLine()) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Add another grain / brand")
                }
                Field("Notes", notes) { notes = it }
                if (validationMessage.isNotBlank()) {
                    Text(validationMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                val detailLines = lines.map { BrandLineRecord(it.brand.trim(), it.bags.toInt(),
                    it.bagKg.toDouble(), it.rate.toDouble(), it.grain.trim()) }
                val grainValue = detailLines.map { it.grain }.distinct().joinToString(", ")
                val totalBags = detailLines.sumOf { it.bags }
                val totalKg = detailLines.sumOf { it.bags * it.bagKg }
                val totalAmount = detailLines.sumOf { it.bags * it.bagKg * it.ratePerKg }
                val primary = detailLines.first()
                val base = initialOrder ?: OrderEntity(
                    orderDate = date, customer = customer.trim(), grain = grainValue,
                    brandMill = mill.trim(), bags = totalBags,
                    bagKg = if (totalBags > 0) totalKg / totalBags else primary.bagKg,
                    ratePerKg = if (totalKg > 0) totalAmount / totalKg else primary.ratePerKg,
                    notes = notes, lastUpdated = today(), millName = mill.trim(),
                    brandName = detailLines.joinToString(", ") { it.brand }
                )
                val saved = base.copy(
                    orderDate = date, customer = customer.trim(), grain = grainValue,
                    brandMill = mill.trim(), bags = totalBags,
                    bagKg = if (totalBags > 0) totalKg / totalBags else primary.bagKg,
                    ratePerKg = if (totalKg > 0) totalAmount / totalKg else primary.ratePerKg,
                    notes = notes, lastUpdated = today(), millName = mill.trim(),
                    brandName = detailLines.joinToString(", ") { it.brand },
                    brandDetails = encodeBrandLines(detailLines)
                )
                onSave(listOf(saved))
            }) { Text(if (initialOrder == null) "Save order" else "Save changes") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MasterDataDialog(
    entries: List<String>,
    mills: List<String>,
    brandsByMillGrain: Map<String, Map<String, List<String>>>,
    grainsByMill: Map<String, List<String>>,
    onAdd: (String, String, String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var category by remember { mutableStateOf("Customer") }
    var selectedMill by remember { mutableStateOf(mills.firstOrNull().orEmpty()) }
    LaunchedEffect(mills) {
        if (selectedMill.isBlank() || selectedMill !in mills) {
            selectedMill = mills.firstOrNull().orEmpty()
        }
    }
    var scopeGrain by remember { mutableStateOf("") }
    var grainValue by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    val categories = listOf("Customer", "Mill", "Grain", "Brand + grain")
    val storageCategory = if (category == "Brand + grain") "Brand" else category
    val millGrains = (grainsByMill[selectedMill].orEmpty() + brandsByMillGrain[selectedMill].orEmpty().keys).distinct().sorted()
    val visible = remember(entries, storageCategory, selectedMill, scopeGrain) {
        entries.filter { entry ->
            val parts = entry.split("|", limit = 4)
            when (storageCategory) {
                "Brand" -> parts.size == 4 && parts[0] == "Brand" && parts[1] == selectedMill && parts[2] == scopeGrain
                "Grain" -> parts.size == 3 && parts[0] == "Grain" && parts[1] == selectedMill
                else -> parts.size == 3 && parts[0] == storageCategory && parts[1].isEmpty()
            }
        }.sortedBy { it.substringAfterLast("|").lowercase(Locale.ROOT) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage master data") },
        text = {
            Column(Modifier.heightIn(max = 540.dp).verticalScroll(rememberScrollState())) {
                Text("Register grains and brands separately for each mill. The same grain or brand name can be used by multiple mills without mixing their lists.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    categories.forEach { item ->
                        FilterChip(selected = category == item, onClick = { category = item; value = "" }, label = { Text(item) })
                    }
                }
                if (category == "Brand + grain") {
                    SuggestionField("Mill", selectedMill, mills, onRemove = {}) { selectedMill = it; scopeGrain = ""; grainValue = "" }
                    SuggestionField("Grain for this mill", grainValue, millGrains, onRemove = {}) { grainValue = it }
                    OutlinedTextField(value, { value = it }, label = { Text("Brand name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Button(enabled = selectedMill.isNotBlank() && grainValue.isNotBlank() && value.isNotBlank(), onClick = {
                        onAdd("Brand", "$selectedMill|${grainValue.trim()}", value.trim())
                        scopeGrain = grainValue.trim()
                        grainValue = ""
                        value = ""
                    }, modifier = Modifier.fillMaxWidth()) { Text("Add brand for mill and grain") }
                    Text("Brands registered for $selectedMill / ${if (scopeGrain.isBlank()) "selected grain" else scopeGrain}", style = MaterialTheme.typography.titleSmall)
                } else if (category == "Grain") {
                    SuggestionField("Mill", selectedMill, mills, onRemove = {}) { selectedMill = it }
                    OutlinedTextField(value, { value = it }, label = { Text("Grain name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Button(enabled = selectedMill.isNotBlank() && value.isNotBlank(), onClick = {
                        onAdd("Grain", selectedMill, value.trim())
                        value = ""
                    }, modifier = Modifier.fillMaxWidth()) { Text("Add grain for mill") }
                    Text("Grains registered for $selectedMill", style = MaterialTheme.typography.titleSmall)
                } else {
                    OutlinedTextField(value, { value = it }, label = { Text("New ${category.lowercase()} name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Button(enabled = value.isNotBlank(), onClick = { onAdd(storageCategory, "", value); value = "" }, modifier = Modifier.fillMaxWidth()) {
                        Text("Add ${category.lowercase()}")
                    }
                    Text("Saved ${category.lowercase()} names", style = MaterialTheme.typography.titleSmall)
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                if (category == "Brand + grain") {
                    if (mills.isNotEmpty()) SuggestionField("Filter by mill", selectedMill, mills, onRemove = {}) { selectedMill = it; scopeGrain = "" }
                    if (millGrains.isNotEmpty()) SuggestionField("Show brands for grain", scopeGrain, millGrains, onRemove = {}) { scopeGrain = it }
                } else if (category == "Grain" && mills.isNotEmpty()) {
                    SuggestionField("Filter by mill", selectedMill, mills, onRemove = {}) { selectedMill = it }
                }
                if (visible.isEmpty()) Text("No saved entries in this category.", style = MaterialTheme.typography.bodySmall)
                visible.forEach { entry ->
                    val name = entry.substringAfterLast("|")
                    ListItem(
                        headlineContent = { Text(name) },
                        supportingContent = { if (category == "Brand + grain") Text("Mill: $selectedMill • Grain: $scopeGrain") },
                        trailingContent = {
                            IconButton(onClick = { onRemove(entry) }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Remove $name")
                            }
                        }
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SuggestionField(label: String, value: String, suggestions: List<String>, onRemove: (String) -> Unit = {}, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val matches = remember(value, suggestions) {
        if (value.isBlank()) suggestions.take(8)
        else suggestions.filter { it.contains(value.trim(), ignoreCase = true) }.take(8)
    }
    ExposedDropdownMenuBox(expanded = expanded && matches.isNotEmpty(), onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = value,
            onValueChange = { change(it) },
            label = { Text(label) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).menuAnchor(),
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded && matches.isNotEmpty()) }
        )
        ExposedDropdownMenu(expanded = expanded && matches.isNotEmpty(), onDismissRequest = { expanded = false }) {
            matches.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = { change(option); expanded = false },
                    trailingIcon = {
                        IconButton(onClick = { onRemove(option) }) {
                            Icon(Icons.Default.Close, contentDescription = "Remove $option from saved suggestions", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun Field(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), singleLine = true)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrderDetailDialog(order: OrderEntity, dao: BrokerDao, onDismiss: () -> Unit, onEdit: (OrderEntity) -> Unit, onDelete: (OrderEntity) -> Unit) {
    val scope = rememberCoroutineScope()
    val payments by dao.observePayments(order.id).collectAsState(initial = emptyList())
    var amount by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(today()) }
    var method by remember { mutableStateOf("Cash") }
    var note by remember { mutableStateOf("") }
    var delivery by remember { mutableStateOf(order.deliveryStatus) }
    var confirmDelete by remember { mutableStateOf(false) }
    val received = payments.filter { it.partyType == "CUSTOMER_RECEIPT" }.sumOf { it.amount }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Order #${order.id} • ${order.customer}") },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                Text("${order.grain} • ${order.bags} bags • ${"%.1f".format(Locale.US, order.totalKg)} kg")
                Text("Mill: ${order.millName.ifBlank { order.brandMill }}")
                Text("Brand breakdown:")
                order.brandLines.forEach { line ->
                    Text("• ${line.grain.ifBlank { order.grain }} — ${line.brand}: ${line.bags} bags × ${line.bagKg} kg @ ${money(line.ratePerKg)}/kg")
                }
                Text("Order value: ${money(order.amount)}")
                Text("Payments received: ${money(received)}")
                Text("Customer balance: ${money((order.amount-received).coerceAtLeast(0.0))}")
                Text("Last order update: ${order.lastUpdated}")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onEdit(order) }, modifier = Modifier.weight(1f)) { Text("Edit order") }
                    OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.weight(1f), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete order") }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Delivery status", style = MaterialTheme.typography.titleSmall)
                Row {
                    listOf("Pending", "Dispatched", "Delivered").forEach { s ->
                        FilterChip(selected=delivery==s, onClick={ delivery=s }, label={Text(s)}, modifier=Modifier.padding(end=3.dp))
                    }
                }
                Button(onClick={ scope.launch { dao.updateOrder(order.copy(deliveryStatus=delivery,lastUpdated=today())); onDismiss() } }, modifier=Modifier.fillMaxWidth()) { Text("Save delivery status") }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Add payment entry", style = MaterialTheme.typography.titleSmall)
                Field("Amount (₹)", amount) { amount=it }
                DateField("Payment date", date) { date=it }
                Field("Method (Cash / UPI / Bank)", method) { method=it }
                Field("Reference / note", note) { note=it }
                Button(enabled=(amount.toDoubleOrNull() ?: 0.0)>0, onClick={
                    scope.launch {
                        dao.insertPayment(PaymentEntity(orderId=order.id,partyType="CUSTOMER_RECEIPT",partyName=order.customer,amount=amount.toDouble(),paymentDate=date,method=method,note=note,lastUpdated=today()))
                        amount=""; note=""
                    }
                }, modifier=Modifier.fillMaxWidth()) { Text("Record payment") }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Payment history", style = MaterialTheme.typography.titleSmall)
                payments.filter { it.partyType == "CUSTOMER_RECEIPT" }.forEach { p -> Text("${p.paymentDate} • Payment • ${money(p.amount)} • ${p.method}") }
            }
        },
        confirmButton={ TextButton(onClick=onDismiss){Text("Close")} }
    )
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete order #${order.id}?") },
            text = { Text("This permanently deletes the order and all payment entries linked to it. This cannot be undone.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete(order) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete permanently") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

private data class MillSummary(
    val name: String,
    val orderCount: Int,
    val pendingOrders: List<OrderEntity>,
    val pendingKg: Double,
    val pendingBags: Int,
    val brands: List<String>
)

@Composable
fun MillScreen(orders: List<OrderEntity>, dao: BrokerDao, rangeStart: String?, rangeEnd: String?, onAddForMill: (String) -> Unit) {
    var subTab by remember { mutableIntStateOf(0) }
    val ordersByMill = remember(orders) { orders.filter { it.millName.isNotBlank() || it.brandMill.isNotBlank() }.groupBy { it.millName.ifBlank { it.brandMill } } }
    val mills = remember(ordersByMill) { ordersByMill.keys.sorted() }
    val millSummaries = remember(ordersByMill) {
        ordersByMill.map { (mill, rows) ->
            val pending = rows.filter { it.deliveryStatus == "Pending" }
            MillSummary(
                name = mill,
                orderCount = rows.size,
                pendingOrders = pending,
                pendingKg = pending.sumOf { it.totalKg },
                pendingBags = pending.sumOf { it.bags },
                brands = rows.asSequence().flatMap { it.brandLines.asSequence() }
                    .map { it.brand }.filter { it.isNotBlank() }.distinct().sorted().toList()
            )
        }.sortedBy { it.name }
    }
    val allDispatches by dao.observeTruckDispatches().collectAsState(initial = emptyList())
    val dispatches = remember(allDispatches, rangeStart, rangeEnd) { allDispatches.filter { dateInRange(it.dispatchDate, rangeStart, rangeEnd) } }
    Column(Modifier.fillMaxSize()) {
        Text("Mill register", style = MaterialTheme.typography.headlineSmall)
        TabRow(selectedTabIndex = subTab) {
            Tab(selected = subTab == 0, onClick = { subTab = 0 }, text = { Text("Mill orders") })
            Tab(selected = subTab == 1, onClick = { subTab = 1 }, text = { Text("Truck planning") })
            Tab(selected = subTab == 2, onClick = { subTab = 2 }, text = { Text("Dispatched") })
        }
        if (subTab == 0) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                items(millSummaries, key = { it.name }, contentType = { "mill-summary" }) { summary ->
                    ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp)) {
                        Text(summary.name, style = MaterialTheme.typography.titleMedium)
                        Text("${summary.orderCount} total orders • ${summary.pendingOrders.size} pending")
                        Text("Pending tonnage: " + "%.3f".format(Locale.US, summary.pendingKg / 1000.0) + " MT")
                        Text("Brands: " + summary.brands.joinToString().ifBlank { "No brands recorded" }, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { onAddForMill(summary.name) }) { Text("Add order for this mill") }
                    } }
                }
                if (millSummaries.isEmpty()) item { Text("No mills recorded yet. Add an order and enter its mill name.") }
            }
        } else if (subTab == 1) {
            Text("Only Pending orders are included. Dispatched and Delivered orders are excluded.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                millSummaries.forEach { summary ->
                    item(key = "mill-header-${summary.name}", contentType = "mill-header") {
                        ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp)) {
                            Text(summary.name, style = MaterialTheme.typography.titleMedium)
                            Text("%.3f".format(Locale.US, summary.pendingKg / 1000.0) + " MT pending", style = MaterialTheme.typography.headlineSmall)
                            Text("${summary.pendingOrders.size} pending orders • ${summary.pendingBags} bags")
                        } }
                    }
                    items(summary.pendingOrders, key = { "mill-order-${it.id}" }, contentType = { "mill-order" }) { order ->
                        ListItem(
                            headlineContent = { Text("#${order.id} • ${order.customer}") },
                            supportingContent = { Text("${order.grain} • ${order.bags} bags × ${order.bagKg.toInt()} kg") }
                        )
                    }
                }
                if (millSummaries.isEmpty()) item { Text("No mill orders available for truck planning.") }
            }
        } else {
            TruckDispatchScreen(orders, dispatches, dao, Modifier.weight(1f))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TruckDispatchScreen(orders: List<OrderEntity>, dispatches: List<TruckDispatchEntity>, dao: BrokerDao, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var plate by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var dispatchDate by remember { mutableStateOf(today()) }
    val selectedIds = remember { mutableStateListOf<Long>() }
    val dispatchedOrders = remember(orders) { orders.filter { it.deliveryStatus == "Dispatched" } }
    val assignedIds = remember(dispatches) { dispatches.flatMap { d -> d.orderIds.split(",").mapNotNull { it.toLongOrNull() } }.toSet() }
    val available = remember(dispatchedOrders, assignedIds) { dispatchedOrders.filter { it.id !in assignedIds } }
    val ordersById = remember(orders) { orders.associateBy { it.id } }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item {
            Text("Compile a truck load", style = MaterialTheme.typography.titleLarge)
            Text(
                "Select orders already marked Dispatched, then record the truck and driver details.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)
            )
            Field("Truck licence plate", plate) { plate = it.uppercase(Locale.ROOT) }
            Field("Driver phone number", phone) { phone = it.filter { ch -> ch.isDigit() || ch == '+' } }
            DateField("Dispatch date", dispatchDate) { dispatchDate = it }
            Text("Unassigned dispatched orders (${available.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
            if (available.isEmpty()) {
                Text("No unassigned dispatched orders. Mark an order as Dispatched from its order details first.", style = MaterialTheme.typography.bodySmall)
            }
        }
        items(available, key = { "available-${it.id}" }) { order ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = order.id in selectedIds,
                        onCheckedChange = { checked ->
                            if (checked) {
                                if (order.id !in selectedIds) selectedIds.add(order.id)
                            } else selectedIds.remove(order.id)
                        }
                    )
                    Column(Modifier.weight(1f)) {
                        Text("#${order.id} • ${order.customer}", style = MaterialTheme.typography.titleSmall)
                        Text("${order.grain} • ${order.bags} bags • ${"%.2f".format(Locale.US, order.totalKg)} kg", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item {
            Button(
                enabled = plate.isNotBlank() && phone.filter { it.isDigit() }.length >= 10 && selectedIds.isNotEmpty(),
                onClick = {
                    val chosen = selectedIds.toList()
                    scope.launch {
                        dao.insertTruckDispatch(
                            TruckDispatchEntity(
                                truckPlate = plate.trim(),
                                driverPhone = phone.trim(),
                                orderIds = chosen.joinToString(","),
                                dispatchDate = dispatchDate.trim(),
                                lastUpdated = today()
                            )
                        )
                        selectedIds.clear()
                        plate = ""
                        phone = ""
                        dispatchDate = today()
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) { Text("Save truck dispatch (${selectedIds.size} orders)") }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Saved truck loads", style = MaterialTheme.typography.titleMedium)
            if (dispatches.isEmpty()) {
                Text("No truck loads compiled yet.", style = MaterialTheme.typography.bodySmall)
            }
        }
        items(dispatches, key = { "dispatch-${it.id}" }) { dispatch ->
            val linked = remember(ordersById, dispatch.orderIds) {
                dispatch.orderIds.split(",").mapNotNull { it.toLongOrNull() }
                    .mapNotNull { ordersById[it] }
            }
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(dispatch.truckPlate, style = MaterialTheme.typography.titleMedium)
                    Text("Driver: ${dispatch.driverPhone} • ${dispatch.dispatchDate}", style = MaterialTheme.typography.bodySmall)
                    Text("${linked.size} orders • ${"%.3f".format(Locale.US, linked.sumOf { it.totalKg } / 1000.0)} MT", style = MaterialTheme.typography.bodyMedium)
                    linked.forEach { Text("#${it.id} • ${it.customer} • ${it.grain} • ${it.bags} bags", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Metric(label: String, value: String) {
    ElevatedCard(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleLarge)
        }
    }
}



@Composable
fun PaymentsScreen(orders: List<OrderEntity>, entries: List<PaymentEntity>) {
    val ordersById = remember(orders) { orders.associateBy { it.id } }
    val customerPayments = remember(entries) { entries.filter { it.partyType == "CUSTOMER_RECEIPT" } }
    val received = remember(customerPayments) { customerPayments.sumOf { it.amount } }
    Column(Modifier.fillMaxSize()) {
        Text("Payments", style = MaterialTheme.typography.headlineSmall)
        ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Payments received", style = MaterialTheme.typography.titleMedium)
                Text(money(received), style = MaterialTheme.typography.headlineSmall)
                Text("${customerPayments.size} payment entries in the selected period", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text("Transaction history", style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.weight(1f)) {
            items(customerPayments, key = { it.id }) { payment ->
                val order = ordersById[payment.orderId]
                ListItem(
                    headlineContent = { Text("Payment • ${money(payment.amount)}") },
                    supportingContent = { Text("${order?.customer ?: payment.partyName} • ${payment.paymentDate} • ${payment.method}\nLast updated: ${payment.lastUpdated}") }
                )
                HorizontalDivider()
            }
        }
    }
}
