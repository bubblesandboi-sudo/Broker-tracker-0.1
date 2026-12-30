package in.grainbroker.tracker

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.room.*
import androidx.room.withTransaction
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@Entity(tableName = "orders")
data class OrderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val orderDate: String,
    val customer: String,
    val grain: String,
    val brandMill: String,
    val bags: Int,
    val bagKg: Double,
    val ratePerQuintal: Double,
    val deliveryStatus: String = "Pending",
    val notes: String = "",
    val lastUpdated: String
) {
    val totalKg: Double get() = bags * bagKg
    val amount: Double get() = totalKg / 100.0 * ratePerQuintal
}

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
    @Query("SELECT * FROM payments WHERE orderId = :orderId ORDER BY paymentDate DESC, id DESC")
    fun observePayments(orderId: Long): kotlinx.coroutines.flow.Flow<List<PaymentEntity>>
    @Query("SELECT * FROM payments ORDER BY paymentDate DESC, id DESC")
    fun observeAllPayments(): kotlinx.coroutines.flow.Flow<List<PaymentEntity>>
    @Insert suspend fun insertPayment(payment: PaymentEntity)
    @Query("SELECT COALESCE(SUM(amount),0) FROM payments WHERE orderId=:id AND partyType='CUSTOMER_RECEIPT'")
    suspend fun received(id: Long): Double
    @Query("SELECT COALESCE(SUM(amount),0) FROM payments WHERE orderId=:id AND partyType='MILL_PAYMENT'")
    suspend fun paidToMill(id: Long): Double
}

@Database(entities = [OrderEntity::class, PaymentEntity::class], version = 1, exportSchema = false)
abstract class BrokerDb : RoomDatabase() {
    abstract fun dao(): BrokerDao
    companion object {
        @Volatile private var INSTANCE: BrokerDb? = null
        fun get(context: android.content.Context) = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, BrokerDb::class.java, "grain_broker.db").build().also { INSTANCE = it }
        }
    }
}

private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
private fun money(v: Double) = "₹" + "%,.2f".format(Locale("en","IN"), v)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dao = BrokerDb.get(this).dao()
        setContent { MaterialTheme { BrokerApp(dao) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrokerApp(dao: BrokerDao) {
    val scope = rememberCoroutineScope()
    val orders by dao.observeOrders().collectAsState(initial = emptyList())
    var tab by remember { mutableStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<OrderEntity?>(null) }
    var search by remember { mutableStateOf("") }

    val filtered = orders.filter { search.isBlank() || it.customer.contains(search, true) || it.grain.contains(search, true) || it.brandMill.contains(search, true) }
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Grain Broker Tracker") })
        },
        floatingActionButton = {
            if (tab == 1) FloatingActionButton(onClick = { showAdd = true }) { Icon(Icons.Default.Add, "Add order") }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.Default.Dashboard, null) }, label = { Text("Overview") })
                NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.ReceiptLong, null) }, label = { Text("Orders") })
                NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.AccountBalanceWallet, null) }, label = { Text("Payments") })
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(16.dp)) {
            when (tab) {
                0 -> Dashboard(orders, dao)
                1 -> {
                    OutlinedTextField(search, { search = it }, label = { Text("Search customer, grain or mill") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(filtered, key = { it.id }) { order ->
                            OrderCard(order, dao) { selected = order }
                        }
                    }
                }
                else -> PaymentsScreen(orders, dao)
            }
        }
    }
    if (showAdd) AddOrderDialog(
        onDismiss = { showAdd = false },
        onSave = { order -> scope.launch { dao.insertOrder(order); showAdd = false } }
    )
    selected?.let { order ->
        OrderDetailDialog(order, dao, onDismiss = { selected = null })
    }
}

@Composable
fun Dashboard(orders: List<OrderEntity>, dao: BrokerDao) {
    val scope = rememberCoroutineScope()
    var totalReceived by remember { mutableDoubleStateOf(0.0) }
    var totalMillPaid by remember { mutableDoubleStateOf(0.0) }
    var outstanding by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(orders) {
        totalReceived = orders.sumOf { dao.received(it.id) }
        totalMillPaid = orders.sumOf { dao.paidToMill(it.id) }
        outstanding = orders.sumOf { (it.amount - dao.received(it.id)).coerceAtLeast(0.0) }
    }
    Text("Business overview", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(12.dp))
    Metric("Orders recorded", orders.size.toString())
    Metric("Total order value", money(orders.sumOf { it.amount }))
    Metric("Customer payments received", money(totalReceived))
    Metric("Customer outstanding", money(outstanding))
    Metric("Payments to mills", money(totalMillPaid))
    Metric("Awaiting delivery", orders.count { it.deliveryStatus != "Delivered" }.toString())
    Spacer(Modifier.height(12.dp))
    Text("Recent orders", style = MaterialTheme.typography.titleMedium)
    orders.take(5).forEach { Text("• ${it.customer} — ${it.grain}, ${it.bags} bags — ${it.orderDate}") }
}

@Composable
fun Metric(label: String, value: String) {
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
fun OrderCard(order: OrderEntity, dao: BrokerDao, onClick: () -> Unit) {
    var received by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(order.id) { received = dao.received(order.id) }
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("#${order.id}  ${order.customer}", style = MaterialTheme.typography.titleMedium)
                Text(order.orderDate, style = MaterialTheme.typography.bodySmall)
            }
            Text("${order.grain} • ${order.brandMill.ifBlank { "No mill specified" }}")
            Text("${order.bags} bags × ${order.bagKg.toInt()} kg  |  ${money(order.amount)}")
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("Payment: " + when { received >= order.amount -> "Paid"; received > 0 -> "Partial"; else -> "Unpaid" })
                Text("Delivery: ${order.deliveryStatus}")
            }
            Text("Last updated: ${order.lastUpdated}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun AddOrderDialog(onDismiss: () -> Unit, onSave: (OrderEntity) -> Unit) {
    var date by remember { mutableStateOf(today()) }
    var customer by remember { mutableStateOf("") }
    var grain by remember { mutableStateOf("") }
    var mill by remember { mutableStateOf("") }
    var bags by remember { mutableStateOf("") }
    var bagKg by remember { mutableStateOf("30") }
    var rate by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    val valid = customer.isNotBlank() && grain.isNotBlank() && (bags.toIntOrNull() ?: 0) > 0 && (bagKg.toDoubleOrNull() ?: 0.0) > 0 && (rate.toDoubleOrNull() ?: -1.0) >= 0
    AlertDialog(onDismissRequest = onDismiss, title = { Text("New order") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Field("Order date (YYYY-MM-DD)", date) { date = it }
                Field("Customer name", customer) { customer = it }
                Field("Grain", grain) { grain = it }
                Field("Brand / mill", mill) { mill = it }
                Field("Number of bags", bags) { bags = it }
                Field("Bag weight in kg", bagKg) { bagKg = it }
                Field("Rate per quintal (₹)", rate) { rate = it }
                Field("Notes", notes) { notes = it }
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onSave(OrderEntity(orderDate=date, customer=customer.trim(), grain=grain.trim(), brandMill=mill.trim(), bags=bags.toInt(), bagKg=bagKg.toDouble(), ratePerQuintal=rate.toDouble(), notes=notes, lastUpdated=today())) }) { Text("Save order") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun Field(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), singleLine = true)
}

@Composable
fun OrderDetailDialog(order: OrderEntity, dao: BrokerDao, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val payments by dao.observePayments(order.id).collectAsState(initial = emptyList())
    var party by remember { mutableStateOf("Customer receipt") }
    var amount by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(today()) }
    var method by remember { mutableStateOf("Cash") }
    var note by remember { mutableStateOf("") }
    var delivery by remember { mutableStateOf(order.deliveryStatus) }
    val received = payments.filter { it.partyType == "CUSTOMER_RECEIPT" }.sumOf { it.amount }
    val millPaid = payments.filter { it.partyType == "MILL_PAYMENT" }.sumOf { it.amount }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Order #${order.id} • ${order.customer}") },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                Text("${order.grain} • ${order.bags} bags × ${order.bagKg} kg")
                Text("Order value: ${money(order.amount)}")
                Text("Customer received: ${money(received)}")
                Text("Customer balance: ${money((order.amount-received).coerceAtLeast(0.0))}")
                Text("Paid to mill: ${money(millPaid)}")
                Text("Last order update: ${order.lastUpdated}")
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
                Row {
                    listOf("Customer receipt", "Mill payment").forEach { p ->
                        FilterChip(selected=party==p,onClick={party=p},label={Text(p)},modifier=Modifier.padding(end=4.dp))
                    }
                }
                Field("Amount (₹)", amount) { amount=it }
                Field("Payment date (YYYY-MM-DD)", date) { date=it }
                Field("Method (Cash / UPI / Bank)", method) { method=it }
                Field("Reference / note", note) { note=it }
                Button(enabled=(amount.toDoubleOrNull() ?: 0.0)>0, onClick={
                    scope.launch {
                        dao.insertPayment(PaymentEntity(orderId=order.id,partyType=if(party=="Customer receipt") "CUSTOMER_RECEIPT" else "MILL_PAYMENT",partyName=if(party=="Customer receipt") order.customer else order.brandMill,amount=amount.toDouble(),paymentDate=date,method=method,note=note,lastUpdated=today()))
                        amount=""; note=""
                    }
                }, modifier=Modifier.fillMaxWidth()) { Text("Record payment") }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Payment history", style = MaterialTheme.typography.titleSmall)
                payments.forEach { p -> Text("${p.paymentDate} • ${p.partyType.replace("_"," ")} • ${money(p.amount)} • ${p.method}") }
            }
        },
        confirmButton={ TextButton(onClick=onDismiss){Text("Close")} }
    )
}

@Composable
fun PaymentsScreen(orders: List<OrderEntity>, dao: BrokerDao) {
    var entries by remember { mutableStateOf(emptyList<PaymentEntity>()) }
    LaunchedEffect(Unit) { dao.observeAllPayments().collect { entries=it } }
    val received=entries.filter { it.partyType=="CUSTOMER_RECEIPT" }.sumOf { it.amount }
    val paid=entries.filter { it.partyType=="MILL_PAYMENT" }.sumOf { it.amount }
    Text("Payment summary", style=MaterialTheme.typography.headlineSmall)
    Metric("Received from customers", money(received))
    Metric("Paid to mills", money(paid))
    Text("Transaction history", style=MaterialTheme.typography.titleMedium)
    LazyColumn {
        items(entries, key={it.id}) { p ->
            val order=orders.find { it.id==p.orderId }
            ListItem(
                headlineContent={Text("${if(p.partyType=="CUSTOMER_RECEIPT") "Received" else "Paid to mill"} • ${money(p.amount)}")},
                supportingContent={Text("${order?.customer ?: p.partyName} • ${p.paymentDate} • ${p.method}\nLast updated: ${p.lastUpdated}")}
            )
            HorizontalDivider()
        }
    }
}
