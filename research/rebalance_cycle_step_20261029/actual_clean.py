from pathlib import Path
from decimal import Decimal as D
from collections import deque,defaultdict
import json,csv
R=Path(__file__).resolve().parent
j=json.loads((R/'production_snapshot.json').read_text());groups=defaultdict(list)
for x in j['fills']:
 if x['side'] in ('BUY','SELL'):groups[x['client_order_id']].append(x)
manual={k for k,v in groups.items() if any(json.loads(x.get('config_json') or '{}').get('manualPositionAdjustment') for x in v)}
abnormal={'RBAL_BTCUSDT_PB_mvix8cq0_327d22'};assert len(manual)==1
assert sum(D(x['qty']) for x in groups[next(iter(manual))])==D('.028')
assert sum(D(x['qty']) for x in groups[next(iter(abnormal))])==D('.1')
excluded=manual|abnormal
tr=[x for x in j['fills'] if x['side'] in ('BUY','SELL') and x['client_order_id'] not in excluded]
fields=['timestamp_ms','side','qty','price','fee','kind','client_order_id','execution_id']
with (R/'actual_clean_trades.csv').open('w') as f:
 w=csv.DictWriter(f,fieldnames=fields);w.writeheader()
 for x in tr:w.writerow(dict(timestamp_ms=x['fill_time_millis'],side=x['side'],qty=x['qty'],price=x['price'],fee=x['fee'],kind='initial' if '_I_' in x['client_order_id'] else 'grid',client_order_id=x['client_order_id'],execution_id=x['execution_id']))
removed=[dict(order_id=k,executions=len(groups[k]),qty=str(sum(D(x['qty']) for x in groups[k])),side=groups[k][0]['side'],price=groups[k][0]['price'],fee=str(sum(D(x['fee']) for x in groups[k])),timestamp_ms=groups[k][0]['fill_time_millis']) for k in sorted(excluded)]
(R/'exclusions.json').write_text(json.dumps(removed,indent=2));print('excluded',removed)
q=sum(D(x['qty'])*(1 if x['side']=='BUY' else -1) for x in tr);value=sum(D(x['value'])*(1 if x['side']=='BUY' else -1) for x in tr);fees=sum(D(x['fee']) for x in tr)
print('clean',dict(executions=len(tr),orders=len({x['client_order_id'] for x in tr}),qty=str(q),value=str(value),trading_fee=str(fees),pnl_excluding_funding=str(q*D(str(j['summary']['marketPrice']))-value-fees)))
