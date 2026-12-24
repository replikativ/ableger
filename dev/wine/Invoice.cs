using System; using System.IO; using System.Data; using System.Drawing; using System.Windows.Forms; using System.Globalization;
class Invoice : Form {
  DataTable t = new DataTable("lines"); TextBox item = new TextBox(), price = new TextBox(); Label total = new Label(); int ticks;
  Invoice() {
    Text = "Invoices"; Width = 640; Height = 480; Left = 100; Top = 100; StartPosition = FormStartPosition.Manual;
    t.Columns.Add("Item"); t.Columns.Add("Price", typeof(decimal));
    var menu = new MenuStrip(); menu.Items.Add("File"); menu.Items.Add("Customers"); menu.Items.Add("Reports"); Controls.Add(menu); 
    item.SetBounds(10, 40, 250, 25); price.SetBounds(270, 40, 100, 25);
    var add = new Button { Text = "Add line" }; add.SetBounds(380, 38, 100, 27); AcceptButton = add;
    var grid = new DataGridView { DataSource = t, ReadOnly = true, AllowUserToAddRows = false }; grid.SetBounds(10, 80, 600, 300);
    total.SetBounds(10, 395, 600, 30); total.Font = new Font("Arial", 14);
    add.Click += (s, e) => { t.Rows.Add(item.Text, decimal.Parse(price.Text, CultureInfo.InvariantCulture)); item.Text = price.Text = ""; item.Focus(); Save(); };
    Controls.AddRange(new Control[] { item, price, add, grid, total });
    var tm = new Timer { Interval = 200 }; tm.Tick += (s, e) => { ticks++; Text = "Invoices " + ticks; }; tm.Start(); Save();
  }
  void Save() { decimal s = 0; foreach (DataRow r in t.Rows) s += (decimal)r[1]; total.Text = "Total: " + s.ToString("0.00", CultureInfo.InvariantCulture) + "   CLR " + Environment.Version; t.WriteXml("C:\\invoice.xml"); }
  [STAThread] static void Main() { Application.EnableVisualStyles(); Application.Run(new Invoice()); }
}
