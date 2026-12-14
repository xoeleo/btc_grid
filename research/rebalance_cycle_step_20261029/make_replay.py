from pathlib import Path
r=Path(__file__).resolve().parent
s=(r.parent/'water_exit_2y_20261002/WaterGridBacktest.java').read_text().replace('WaterGridBacktest','CycleStepReplay').replace('ReplayWaterExit','RebalanceWaterExit')
s=s.replace('final GridStrategyConfig config=new GridStrategyConfig','final GridStrategyConfig config;\n    GridStrategyConfig configForStep(String step){return new GridStrategyConfig',1)
s=s.replace('d("0.001"),d("0.85"),d("0.006"),d("5"),d("0.1"),d("5"),d("5"),100,20,20,d("2"),d("0.01"),d("10"),d("0.30"),true,Duration.ofMinutes(15),Duration.ZERO);','d(step),d("0.85"),d("0.006"),d("5"),d("0.1"),d("5"),d("5"),100,20,20,d("2"),d("0.01"),d("10"),d("0.30"),true,Duration.ofMinutes(15),Duration.ZERO);}',1)
s=s.replace('final RebalanceSettings settings=new RebalanceSettings','final RebalanceSettings settings;\n    RebalanceSettings settingsForStep(String step){return new RebalanceSettings',1)
s=s.replace('List.of(new RebalanceBand(ZERO,ONE)),d("0.01"),d("0.001"),d("0.85")','List.of(new RebalanceBand(ZERO,ONE)),d("0.01"),d(step),d("0.85")',1)
s=s.replace('Duration.ofMinutes(15),1,"unused","unused");','Duration.ofMinutes(15),1,"unused","unused");}',1)
s=s.replace('String slip) throws Exception {','String slip,String step,String manual) throws Exception {\n        config=configForStep(step);settings=settingsForStep(step);this.manualEnabled=manual.equals("manual");',1)
s=s.replace('final Path root; final String name, pathMode;','final Path root; final String name, pathMode;\n    boolean started=false,manualSent=false;final boolean manualEnabled;\n    static final long START=1791163761783L,MANUAL=1792594895810L;\n    final BigDecimal START_PRICE=d("86961");')
s=s.replace('new RebalanceWaterExit(null,settings','new RebalanceWaterExit(Path.of("/tmp","rbal-step-"+name+"-"+UUID.randomUUID()+".json"),settings')
s=s.replace('ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,spot,"LONG"','ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,d("0.80003823"),START_PRICE,ledger.snapshot().lastFillPrice(),spot,"LONG"')
s=s.replace('void begin(){','void begin(){\n        started=true;')
s=s.replace('if(cycleStart==null){begin();marketable();return;}','if(cycleStart==null){if(!started){begin();marketable();}return;}')
s=s.replace('fill(found,found.intent.type()==OrderType.MARKET?executionPrice(found.intent.side()):found.intent.price());','fill(found,found.intent.clientOrderId().contains("_I_")?START_PRICE:found.intent.type()==OrderType.MARKET?executionPrice(found.intent.side()):found.intent.price());')
s=s.replace('if(settlement&&funding.containsKey(ts)){','if(cycleStart!=null&&settlement&&funding.containsKey(ts)){')
s=s.replace('marketable();if(doPoll)poll();observe();','''if(manualEnabled&&!manualSent&&ts>=MANUAL&&cycleStart!=null){
            manualSent=true;
            if(q.compareTo(d("0.010"))>=0&&!water.complete()){
                try {water.requestManualReduction(market());}catch(IllegalStateException e){System.out.println("manual skipped: "+e.getMessage());}
            }
        }
        marketable();if(doPoll)poll();observe();''')
s=s.replace('if(water.frozen()||o.intent.clientOrderId().startsWith("RBAL_WATER_")){ledger.applyFill(f);accounting(f);}', '''if(water.frozen()||o.intent.clientOrderId().startsWith("RBAL_WATER_")){
            var before=ledger.snapshot();boolean manual=water.isManualAdjustmentOrder(f.clientOrderId());
            ledger.applyFill(f);accounting(f);
            if(manual){var a=ledger.snapshot();ledger.restore(new com.btcgrid.ledger.model.StrategyLedgerSnapshot(a.symbol(),a.netQty(),a.avgEntryPrice(),a.realizedPnl(),a.floatingPnl(),before.previousFillPrice(),before.lastFillPrice(),before.lastFillSide(),before.lastFillZone(),before.consecutiveBuyFills(),before.consecutiveSellFills(),before.inventoryMode(),a.updatedAt()));}
        }''')
s=s.replace('o.intent.clientOrderId().startsWith("RBAL_WATER_")||','o.intent.clientOrderId().startsWith("RBAL_WATER_")||o.intent.clientOrderId().startsWith("RBAL_MANUAL_")||')
s=s.replace('(f.clientOrderId().startsWith("RBAL_FUNDING_")?"funding_cash_cover":','(water.isManualAdjustmentOrder(f.clientOrderId())?"manual":f.clientOrderId().startsWith("RBAL_FUNDING_")?"funding_cash_cover":')
s=s.replace('point(t,p[0],m[0],true,true);','''if(t+60000<=START)continue;
                if(t<START){
                    time=Instant.ofEpochMilli(START);spot=START_PRICE;mark=START_PRICE;firstTime=START;lastTime=START;
                    poll();observe();segment(START,t+60000,START_PRICE,p[3],START_PRICE,m[3]);point(t+60000,p[3],m[3],false,true);bars++;continue;
                }
                point(t,p[0],m[0],true,true);''')
s=s.replace('trades.close();cycleCsv.close();equityCsv.close();fundingCsv.close();','''var snap=JSON.readTree(Files.readString(root.resolve("production_snapshot.json")));
        var endpoint=snap.path("summary").path("marketPrice").decimalValue();
        long cutoff=snap.path("cutoff_ms").asLong();
        segment(lastTime,cutoff,spot,endpoint,mark,endpoint);point(cutoff,endpoint,endpoint,false,true);
        trades.close();cycleCsv.close();equityCsv.close();fundingCsv.close();''')
s=s.replace('result.put("scenario",name);','result.put("base_step",config.baseGridSpacing());result.put("manual_reduction_enabled",manualEnabled);result.put("scenario",name);')
s=s.replace('if(args.length!=6)','if(args.length!=8)').replace('root scenario path maker taker slippage_bps','root scenario path maker taker slippage_bps step manual|none').replace('args[3],args[4],args[5]).run();','args[3],args[4],args[5],args[6],args[7]).run();')
# Optional proportional sizing; keep the observed Cycle seed independent of grid step.
s=s.replace('d(step),d("0.85"),d("0.006"),d("5"),d("0.1")','d(step),d("0.85"),replayBaseQty(),d("5"),replayMaxOrderQty()')
s=s.replace('static BigDecimal d(String s) {return new BigDecimal(s);}', 'static BigDecimal d(String s) {return new BigDecimal(s);}\n    static BigDecimal replayBaseQty(){return d(System.getProperty("replay.baseQty","0.006"));}\n    static BigDecimal replayMaxOrderQty(){return d(System.getProperty("replay.maxOrderQty","0.1"));}')
s=s.replace('void place(OrderIntent i){','void place(OrderIntent i){\n        if(i.clientOrderId().contains("_I_")&&fills==0)i=new OrderIntent(i.symbol(),i.clientOrderId(),i.side(),i.type(),d("0.030"),i.price(),i.reduceOnly(),i.reason());')
s=s.replace('result.put("base_step",config.baseGridSpacing());','result.put("base_step",config.baseGridSpacing());result.put("base_grid_qty",config.baseGridQty());result.put("max_order_qty",config.maxOrderQty());')

(r/'CycleStepReplay.java').write_text(s)
