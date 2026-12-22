  CREATE TABLE IF NOT EXISTS actors(k INTEGER PRIMARY KEY,id TEXT UNIQUE,role TEXT,capacity INTEGER,lat REAL,lng REAL,seen REAL)@@
  CREATE INDEX IF NOT EXISTS active_riders ON actors(role,seen)@@
  CREATE VIRTUAL TABLE IF NOT EXISTS geo USING rtree(k,x1,x2,y1,y2)@@
  CREATE TRIGGER IF NOT EXISTS moved AFTER UPDATE OF seen ON actors WHEN new.role='rider'
  BEGIN INSERT OR REPLACE INTO geo VALUES(new.k,new.lng,new.lng,new.lat,new.lat); END@@
  CREATE TRIGGER IF NOT EXISTS joined AFTER INSERT ON actors WHEN new.role='rider'
  BEGIN INSERT INTO geo VALUES(new.k,new.lng,new.lng,new.lat,new.lat); END@@
  CREATE TABLE IF NOT EXISTS orders(id TEXT PRIMARY KEY,customer_id TEXT REFERENCES actors(id),restaurant_id TEXT REFERENCES actors(id),
  total INTEGER,lat REAL,lng REAL,status TEXT,paid INTEGER,rider_id TEXT REFERENCES actors(id),created REAL,changed REAL,ikey TEXT,payload TEXT,UNIQUE(customer_id,ikey))@@
  CREATE INDEX IF NOT EXISTS loads ON orders(rider_id,status)@@
  CREATE TABLE IF NOT EXISTS payments(id TEXT PRIMARY KEY,order_id TEXT UNIQUE REFERENCES orders)@@
  CREATE TABLE IF NOT EXISTS jobs(order_id TEXT PRIMARY KEY REFERENCES orders,due REAL)@@
  CREATE INDEX IF NOT EXISTS due ON jobs(due)@@
  CREATE TABLE IF NOT EXISTS offers(offer_id TEXT PRIMARY KEY,order_id TEXT REFERENCES orders,rider_id TEXT REFERENCES actors(id),expires REAL,state TEXT)@@
  CREATE UNIQUE INDEX IF NOT EXISTS exclusive ON offers(order_id) WHERE state IN ('open','accepted')@@
  CREATE INDEX IF NOT EXISTS pending ON offers(rider_id,state,expires)@@
  CREATE INDEX IF NOT EXISTS history ON offers(order_id,rider_id,expires)@@

CREATE TABLE IF NOT EXISTS order_events(
  seq INTEGER PRIMARY KEY, order_id TEXT NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
  event TEXT NOT NULL, occurred REAL NOT NULL)@@
CREATE INDEX IF NOT EXISTS event_order ON order_events(order_id,seq)@@
CREATE TRIGGER IF NOT EXISTS order_created AFTER INSERT ON orders
BEGIN INSERT INTO order_events(order_id,event,occurred) VALUES(new.id,new.status,new.created); END@@
CREATE TRIGGER IF NOT EXISTS order_transition AFTER UPDATE OF status ON orders
WHEN old.status IS NOT new.status
BEGIN INSERT INTO order_events(order_id,event,occurred) VALUES(new.id,new.status,new.changed); END@@
CREATE TRIGGER IF NOT EXISTS rider_assigned AFTER UPDATE OF rider_id ON orders
WHEN old.rider_id IS NULL AND new.rider_id IS NOT NULL
BEGIN INSERT INTO order_events(order_id,event,occurred) VALUES(new.id,'RIDER_ASSIGNED',new.changed); END@@
CREATE TRIGGER IF NOT EXISTS order_paid AFTER UPDATE OF paid ON orders
WHEN old.paid=0 AND new.paid=1
BEGIN INSERT INTO order_events(order_id,event,occurred) VALUES(new.id,'PAID',(julianday('now')-2440587.5)*86400); END@@
