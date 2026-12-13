"""Same Cycle seed, proportional base quantity, explicit cap policy; independent Decimal accounting."""
from pathlib import Path
import json,csv
from decimal import Decimal as D
import pandas as pd
from analyze import analyze_frame
R=Path(__file__).resolve().parent

def main():
 with (R/'actual_clean_trades.csv').open() as f:actual=analyze_frame(list(csv.DictReader(f)),'actual_clean')
 actual.update(base_step=.001,base_grid_qty=.006,max_order_qty=.1,cap_policy='actual',order_count=3839)
 rows=[actual]
 expected=[]
 for label,step,qty,cap in [('3permille',D('.003'),D('.018'),D('.3')),('1pct',D('.01'),D('.06'),D('1'))]:
  for policy,c in [('cap01',D('.1')),('scaledcap',cap)]:
   for path in ['olhc','ohlc']:
    name=f'proportional_{label}_{policy}_{path}';expected.append(name)
    j=json.loads((R/name/'summary.json').read_text(),parse_float=D)
    assert D(str(j['base_step']))==step and D(str(j['base_grid_qty']))==qty
    assert qty/step==D('6');assert D(str(j['max_order_qty']))==c
    with (R/name/'trades.csv').open() as f:tr=list(csv.DictReader(f))
    assert D(tr[0]['qty'])==D('.03') and D(tr[0]['price'])==D('86961') and D(tr[0]['fee'])==D('.9130905')
    assert tr[0]['kind']=='initial' and all(x['kind'] in ('grid','initial') for x in tr)
    assert j['manual_reduction_enabled']==False
    assert all(int(x['timestamp_ms'])>=1791163761783 and int(x['timestamp_ms'])<=1793238233444 for x in tr)
    assert j['capital_blocked_buys']==0 and j['funding_cash_cover_events']==0
    assert all(D(x['qty'])<=c and D(x['qty'])%D('.001')==0 and D(x['price'])%D('.1')==0 for x in tr)
    a=analyze_frame(tr,name)
    assert abs(D(str(a['remaining_btc']))-D(str(j['open_qty'])))<D('.0000000001')
    assert abs(D(str(a['total_trading_fee']))-D(str(j['trading_fees'])))<D('.00000001')
    assert abs(D(str(a['marked_pnl_excluding_funding']))-D(str(j['net_pnl']))-D(str(j['funding_paid'])))<D('.0000001')
    a.update(base_step=float(step),base_grid_qty=float(qty),max_order_qty=float(c),cap_policy=policy,order_count=len(tr),grid_fills_at_order_cap=sum(x['kind']=='grid' and D(x['qty'])==c for x in tr),max_grid_fill_qty=float(max(D(x['qty']) for x in tr if x['kind']=='grid')),completed_cycles=j['completed_cycles'],funding_paid=float(j['funding_paid']),marked_pnl_after_funding=float(j['net_pnl']))
    rows.append(a)
    print('PASS proportional sizing, fixed seed, cap, inventory/value/fee reconciliation',name)
 pd.DataFrame(rows).to_csv(R/'proportional_comparison.csv',index=False);(R/'proportional_comparison.json').write_text(json.dumps(rows,indent=2))
 print(pd.DataFrame(rows)[['scenario','base_grid_qty','max_order_qty','order_count','grid_only_paired_net_pnl_lifo','total_trading_fee','remaining_btc','grid_fills_at_order_cap','completed_cycles']].to_string(index=False))
if __name__=='__main__':main()
