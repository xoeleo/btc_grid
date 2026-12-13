from pathlib import Path
from decimal import Decimal as D
from collections import deque
import pandas as pd,json,csv
R=Path(__file__).resolve().parent
snapshot=json.loads((R/'production_snapshot.json').read_text());mark=D(str(snapshot['summary']['marketPrice']))

def analyze_frame(frame,name):
 lots=deque();paired=D(0);gridpair=D(0);seedpair=D(0);qty=D(0);value=D(0);fees=D(0);buys=0;sells=0;matched=D(0);matchedgrid=D(0);peakq=D(0)
 for x in frame:
  q=D(str(x['qty']));p=D(str(x['price']));fee=D(str(x['fee']));original=q;kind=x.get('kind','grid');sgn=1 if x['side']=='BUY' else -1
  qty+=q*sgn;value+=q*p*sgn;fees+=fee;peakq=max(peakq,qty)
  if sgn>0:buys+=1;lots.append([q,p,fee/q,kind])
  else:
   sells+=1
   while q>0:
    assert lots,(name,x)
    lot=lots[-1];n=min(q,lot[0]);profit=n*(p-lot[1]-lot[2]-fee/original);paired+=profit;matched+=n
    if kind=='grid' and lot[3]=='grid':gridpair+=profit;matchedgrid+=n
    else:seedpair+=profit
    q-=n;lot[0]-=n
    if lot[0]==0:lots.pop()
 residual=sum((x[0]*(mark-x[1]-x[2]) for x in lots),D(0));pnl=qty*mark-value-fees
 assert abs(paired+residual-pnl)<D('0.00000001'),(name,paired,residual,pnl)
 return dict(scenario=name,execution_count=buys+sells,buy_executions=buys,sell_executions=sells,total_trading_fee=float(fees),paired_net_pnl_lifo=float(paired),grid_only_paired_net_pnl_lifo=float(gridpair),initial_or_manual_paired_net_pnl=float(seedpair),paired_btc=float(matched),grid_only_paired_btc=float(matchedgrid),remaining_btc=float(qty),unpaired_floating_after_entry_fee=float(residual),marked_pnl_excluding_funding=float(pnl),peak_btc=float(peakq))

def main():
 rows=[]
 with (R/'actual_clean_trades.csv').open() as f:rows.append(analyze_frame(list(csv.DictReader(f)),'actual_clean'))
 for name in ['clean_baseline_olhc','clean_baseline_ohlc','clean_step1pct_olhc','clean_step1pct_ohlc','clean_step3permille_olhc','clean_step3permille_ohlc']:
  p=R/name/'summary.json'
  if not p.exists():continue
  with (R/name/'trades.csv').open() as f:a=analyze_frame(list(csv.DictReader(f)),name)
  summary=json.loads(p.read_text());assert abs(a['total_trading_fee']-float(summary['trading_fees']))<1e-8;assert abs(a['remaining_btc']-float(summary['open_qty']))<1e-9;assert abs(a['marked_pnl_excluding_funding']-float(summary['net_pnl'])-float(summary['funding_paid']))<1e-7
  a['funding_paid']=float(summary['funding_paid']);a['marked_pnl_after_funding']=float(summary['net_pnl']);rows.append(a)
 pd.DataFrame(rows).to_csv(R/'comparison.csv',index=False);(R/'comparison.json').write_text(json.dumps(rows,indent=2));print(pd.DataFrame(rows).to_string(index=False))
if __name__=='__main__':main()
